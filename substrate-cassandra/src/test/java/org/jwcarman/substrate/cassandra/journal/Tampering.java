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
package org.jwcarman.substrate.cassandra.journal;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.BatchStatement;
import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.datastax.oss.driver.api.core.cql.Statement;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Predicate;

/** A session that notes what is asked of Cassandra, and can get in the way. */
final class Tampering {

  /** Does something in the place of a statement, or along with it. */
  interface Trick {
    ResultSet play(Statement<?> statement, Function<Statement<?>, ResultSet> cassandra);
  }

  private final CqlSession real;
  private final List<Statement<?>> statements = new CopyOnWriteArrayList<>();
  private final List<Play> plays = new CopyOnWriteArrayList<>();

  private record Play(Predicate<Statement<?>> when, Trick trick) {}

  Tampering(CqlSession real) {
    this.real = real;
  }

  CqlSession session() {
    return (CqlSession)
        Proxy.newProxyInstance(
            CqlSession.class.getClassLoader(), new Class<?>[] {CqlSession.class}, this::invoke);
  }

  List<Statement<?>> statements() {
    return statements;
  }

  /** Plays each trick once, in turn, when a change is made. */
  void onChanges(Trick... tricks) {
    for (Trick trick : tricks) {
      plays.add(new Play(BatchStatement.class::isInstance, trick));
    }
  }

  /** Plays a trick whenever a statement fits. */
  void always(Predicate<Statement<?>> when, Trick trick) {
    always = new Play(when, trick);
  }

  private Play always = new Play(_ -> false, (statement, cassandra) -> cassandra.apply(statement));

  private Object invoke(Object proxy, Method method, Object[] arguments) throws Throwable {
    if (method.getName().equals("execute") && arguments[0] instanceof Statement<?> statement) {
      statements.add(statement);
      if (always.when().test(statement)) {
        return always.trick().play(statement, real::execute);
      }
      if (!plays.isEmpty() && plays.getFirst().when().test(statement)) {
        return plays.removeFirst().trick().play(statement, real::execute);
      }
      return real.execute(statement);
    }
    try {
      return method.invoke(real, arguments);
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
  }
}
