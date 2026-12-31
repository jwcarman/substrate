/*
 * Copyright © 2026 James Carman
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jwcarman.substrate.redis.journal;

/**
 * What the journal does in Redis. {@code KEYS[1]} is the journal's record, {@code KEYS[2]} the
 * stream of its entries, and {@code ARGV[1]} its token. Each script returns an array that begins
 * with a status. Redis stops the clock while a script runs, for expiry as well.
 */
final class RedisJournalScripts {

  static final String OK = "ok";
  static final String GONE = "gone";
  static final String COMPLETED = "completed";
  static final String TAKEN = "taken";

  /**
   * Reads the record. A journal that has had entries but has no stream is gone: Redis ran short of
   * memory and evicted the stream. An emptied stream still exists.
   */
  private static final String RECORD =
      """
      local record = redis.call('HMGET', KEYS[1], 'token', 'completed', 'inactivity', 'ms', 'seq')
      local live = record[1] and not (record[4] and redis.call('EXISTS', KEYS[2]) == 0)
      """;

  private static final String THE_LIVE_JOURNAL =
      RECORD
          + """
          if not live or record[1] ~= ARGV[1] then return {'gone'} end
          """;

  private static final String CLOCK =
      """
      local time = redis.call('TIME')
      local now = time[1] * 1000 + math.floor(time[2] / 1000)
      local function whole(number) return string.format('%.0f', number) end
      """;

  /** {@code ARGV}: token, inactivity TTL. The same token again is the same call, sent twice. */
  static final RedisScript CREATE =
      new RedisScript(
          RECORD
              + """
              if live then return {record[1] == ARGV[1] and 'ok' or 'taken'} end
              redis.call('DEL', KEYS[1], KEYS[2])
              redis.call('HSET', KEYS[1], 'token', ARGV[1], 'inactivity', ARGV[2])
              if ARGV[2] ~= '0' then redis.call('PEXPIRE', KEYS[1], ARGV[2]) end
              return {'ok'}
              """);

  /** Returns the token. */
  static final RedisScript FIND =
      new RedisScript(
          RECORD
              + """
              if not live then return {'gone'} end
              return {'ok', record[1]}
              """);

  /**
   * {@code ARGV}: token, data, entry TTL, maximum length. Returns the ID.
   *
   * <p>The ID is the time in milliseconds, and the microseconds within it times 1,000. So a journal
   * that takes over a name continues higher, even within one millisecond. The two oldest entries
   * are removed if they have expired, which keeps up with appends that have one TTL.
   */
  static final RedisScript APPEND =
      new RedisScript(
          THE_LIVE_JOURNAL
              + CLOCK
              + """
              if record[2] then return {'completed'} end
              local ms, seq = now, (time[2] % 1000) * 1000
              local lastMs, lastSeq = tonumber(record[4] or 0), tonumber(record[5] or 0)
              if ms < lastMs or (ms == lastMs and seq <= lastSeq) then
                ms, seq = lastMs, lastSeq + 1
              end
              local id = whole(ms) .. '-' .. whole(seq)
              for _, entry in ipairs(redis.call('XRANGE', KEYS[2], '-', '+', 'COUNT', 2)) do
                local expires = entry[2][4]
                if expires ~= '' and tonumber(expires) <= now then
                  redis.call('XDEL', KEYS[2], entry[1])
                end
              end
              local expires = ARGV[3] == '0' and '' or whole(now + ARGV[3])
              redis.call('XADD', KEYS[2], 'MAXLEN', '~', ARGV[4], id,
                  'data', ARGV[2], 'expires', expires)
              redis.call('HSET', KEYS[1], 'ms', whole(ms), 'seq', whole(seq))
              if record[3] ~= '0' then
                local deadline = whole(now + record[3])
                redis.call('PEXPIREAT', KEYS[1], deadline)
                redis.call('PEXPIREAT', KEYS[2], deadline)
              end
              return {'ok', id}
              """);

  /**
   * Returns the ID of the last entry that was looked at, or nothing if there was none, and those
   * that are living. Expired ones are removed, so that no later read has to pass them. If Redis
   * refuses to write just now, they stay, and the read works all the same.
   */
  private static final String THE_LIVING =
      """
      local living = {}
      for _, entry in ipairs(found) do
        local expires = entry[2][4]
        if expires ~= '' and tonumber(expires) <= now then
          redis.pcall('XDEL', KEYS[2], entry[1])
        else
          living[#living + 1] = entry
        end
      end
      return {'ok', #found > 0 and found[#found][1] or '', living}
      """;

  /** {@code ARGV}: token, ID, count of entries to look at. */
  static final RedisScript READ_AFTER =
      new RedisScript(
          THE_LIVE_JOURNAL
              + CLOCK
              + """
              local read = redis.call('XREAD', 'COUNT', ARGV[3], 'STREAMS', KEYS[2], ARGV[2])
              local found = read and read[1][2] or {}
              """
              + THE_LIVING);

  /** {@code ARGV}: token, end, count of entries to look at, from the end backwards. */
  static final RedisScript READ_BACKWARDS =
      new RedisScript(
          THE_LIVE_JOURNAL
              + CLOCK
              + """
              local found = redis.call('XREVRANGE', KEYS[2], ARGV[2], '-', 'COUNT', ARGV[3])
              """
              + THE_LIVING);

  /** {@code ARGV}: token, retention TTL. */
  static final RedisScript COMPLETE =
      new RedisScript(
          THE_LIVE_JOURNAL
              + CLOCK
              + """
              redis.call('HSET', KEYS[1], 'completed', '1')
              for _, key in ipairs(KEYS) do
                if ARGV[2] == '0' then
                  redis.call('PERSIST', key)
                else
                  redis.call('PEXPIREAT', key, whole(now + ARGV[2]))
                end
              end
              return {'ok'}
              """);

  static final RedisScript IS_COMPLETE =
      new RedisScript(
          THE_LIVE_JOURNAL
              + """
              return {record[2] and 'completed' or 'ok'}
              """);

  static final RedisScript DELETE =
      new RedisScript(
          """
          if redis.call('HGET', KEYS[1], 'token') ~= ARGV[1] then return {'gone'} end
          redis.call('UNLINK', KEYS[1], KEYS[2])
          return {'ok'}
          """);

  private RedisJournalScripts() {}
}
