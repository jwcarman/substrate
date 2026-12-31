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

import io.lettuce.core.RedisNoScriptException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.sync.RedisCommands;
import java.util.List;

/**
 * A Lua script, which Redis runs with nothing else in between. It is sent by its digest, and in
 * full only when Redis doesn't know it yet, or any more.
 *
 * @param source the script, which returns an array
 */
record RedisScript(String source) {

  List<Object> run(RedisCommands<String, String> commands, List<String> keys, String... arguments) {
    String[] keyArray = keys.toArray(String[]::new);
    try {
      return commands.evalsha(commands.digest(source), ScriptOutputType.MULTI, keyArray, arguments);
    } catch (RedisNoScriptException _) {
      return commands.eval(source, ScriptOutputType.MULTI, keyArray, arguments);
    }
  }
}
