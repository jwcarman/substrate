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
package org.jwcarman.substrate.rabbitmq;

import java.util.Map;
import org.jwcarman.substrate.core.autoconfigure.SubstrateAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.InvalidConfigurationPropertyValueException;
import org.springframework.context.annotation.PropertySource;
import org.springframework.core.env.Environment;

@AutoConfiguration(before = SubstrateAutoConfiguration.class)
@EnableConfigurationProperties(RabbitMqProperties.class)
@PropertySource("classpath:substrate-rabbitmq-defaults.properties")
public class RabbitMqAutoConfiguration {

  private static final String JOURNAL_PREFIX = "substrate.rabbitmq.journal";

  RabbitMqAutoConfiguration(Environment environment) {
    rejectJournalProperties(environment);
  }

  /**
   * Without this, an application that kept its journals in RabbitMQ would go on with journals in
   * memory. One that had switched the Journal off to use only the notifier has nothing to change.
   */
  private static void rejectJournalProperties(Environment environment) {
    Map<String, String> properties =
        Binder.get(environment)
            .bind(JOURNAL_PREFIX, Bindable.mapOf(String.class, String.class))
            .orElse(Map.of());
    if (properties.isEmpty() || "false".equalsIgnoreCase(properties.get("enabled"))) {
      return;
    }
    Map.Entry<String, String> first = properties.entrySet().iterator().next();
    throw new InvalidConfigurationPropertyValueException(
        JOURNAL_PREFIX + "." + first.getKey(),
        first.getValue(),
        "substrate-rabbitmq no longer provides a Journal. Add another backend module for journals,"
            + " such as substrate-redis or substrate-postgresql, and remove the "
            + JOURNAL_PREFIX
            + ".* properties.");
  }
}
