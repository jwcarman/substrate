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
package org.jwcarman.substrate.core.autoconfigure;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jwcarman.codec.CodecFactory;
import org.jwcarman.substrate.atom.Atom;
import org.jwcarman.substrate.atom.AtomFactory;
import org.jwcarman.substrate.core.atom.AtomSpi;
import org.jwcarman.substrate.core.atom.DefaultAtomFactory;
import org.jwcarman.substrate.core.journal.DefaultJournalFactory;
import org.jwcarman.substrate.core.journal.JournalLimits;
import org.jwcarman.substrate.core.journal.JournalSpi;
import org.jwcarman.substrate.core.lifecycle.ShutdownCoordinator;
import org.jwcarman.substrate.core.mailbox.DefaultMailboxFactory;
import org.jwcarman.substrate.core.mailbox.MailboxSpi;
import org.jwcarman.substrate.core.memory.atom.InMemoryAtomSpi;
import org.jwcarman.substrate.core.memory.journal.InMemoryJournalSpi;
import org.jwcarman.substrate.core.memory.mailbox.InMemoryMailboxSpi;
import org.jwcarman.substrate.core.memory.notifier.InMemoryNotifier;
import org.jwcarman.substrate.core.notifier.DefaultNotifier;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.notifier.NotifierSpi;
import org.jwcarman.substrate.core.sweep.Sweeper;
import org.jwcarman.substrate.core.transform.PayloadTransformer;
import org.jwcarman.substrate.journal.Journal;
import org.jwcarman.substrate.journal.JournalFactory;
import org.jwcarman.substrate.mailbox.Mailbox;
import org.jwcarman.substrate.mailbox.MailboxFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.PropertySource;

// Substrate's factory beans are @ConditionalOnBean(CodecFactory.class), and @ConditionalOnBean
// only sees bean definitions registered so far. Without an explicit ordering relationship, whether
// the codec auto-configuration has contributed its CodecFactory by the time these conditions are
// evaluated depends on the auto-configuration sorter's alphabetical fallback — that is, on class
// names. Today `org.jwcarman.codec.*` happens to sort before `org.jwcarman.substrate.*`, so it
// works by accident; a codec whose class name sorted later would silently produce an application
// with no Notifier and no factories at all. Declare the dependency instead of relying on the
// accident. Referenced by name because the codec modules are not compile dependencies; an absent
// class makes the entry a no-op.
@AutoConfiguration(
    afterName = {
      "org.jwcarman.codec.autoconfigure.JacksonCodecAutoConfiguration",
      "org.jwcarman.codec.autoconfigure.GsonCodecAutoConfiguration",
      "org.jwcarman.codec.autoconfigure.ProtobufCodecAutoConfiguration"
    })
@EnableConfigurationProperties(SubstrateProperties.class)
@PropertySource("classpath:substrate-defaults.properties")
public class SubstrateAutoConfiguration {

  private static final Log log = LogFactory.getLog(SubstrateAutoConfiguration.class);

  private static final String FALLBACK_WARNING_SUFFIX =
      " implementation found; using in-memory fallback (single-node only). "
          + "For clustered deployments, add a backend module (e.g. substrate-redis).";

  private static String fallbackWarning(String primitive) {
    return "No " + primitive + FALLBACK_WARNING_SUFFIX;
  }

  @Bean
  @ConditionalOnMissingBean(JournalSpi.class)
  public InMemoryJournalSpi journalSpi() {
    log.warn(fallbackWarning("Journal"));
    return new InMemoryJournalSpi();
  }

  @Bean
  @ConditionalOnMissingBean(MailboxSpi.class)
  public InMemoryMailboxSpi mailboxSpi() {
    log.warn(fallbackWarning("Mailbox"));
    return new InMemoryMailboxSpi();
  }

  @Bean
  @ConditionalOnMissingBean(NotifierSpi.class)
  public InMemoryNotifier notifierSpi() {
    log.warn(fallbackWarning("Notifier"));
    return new InMemoryNotifier();
  }

  @Bean
  @ConditionalOnMissingBean(AtomSpi.class)
  public InMemoryAtomSpi atomSpi() {
    log.warn(fallbackWarning("Atom"));
    return new InMemoryAtomSpi();
  }

  @Bean
  @ConditionalOnMissingBean(PayloadTransformer.class)
  public PayloadTransformer payloadTransformer() {
    return PayloadTransformer.IDENTITY;
  }

  @Bean
  public ShutdownCoordinator shutdownCoordinator() {
    return new ShutdownCoordinator();
  }

  @Bean
  @ConditionalOnBean({NotifierSpi.class, CodecFactory.class})
  public Notifier notifier(NotifierSpi notifierSpi, CodecFactory codecFactory) {
    return new DefaultNotifier(notifierSpi, codecFactory);
  }

  @Bean
  @ConditionalOnBean({AtomSpi.class, CodecFactory.class, Notifier.class})
  public AtomFactory atomFactory(
      AtomSpi atomSpi,
      CodecFactory codecFactory,
      PayloadTransformer payloadTransformer,
      Notifier notifier,
      SubstrateProperties properties,
      ShutdownCoordinator shutdownCoordinator) {
    return new DefaultAtomFactory(
        atomSpi,
        codecFactory,
        payloadTransformer,
        notifier,
        properties.atom().maxTtl(),
        properties.atom().subscription().pollInterval(),
        properties.subscription().errorAfter(),
        shutdownCoordinator);
  }

  @Bean
  @ConditionalOnBean({JournalSpi.class, CodecFactory.class, Notifier.class})
  public JournalFactory journalFactory(
      JournalSpi journalSpi,
      CodecFactory codecFactory,
      PayloadTransformer payloadTransformer,
      Notifier notifier,
      SubstrateProperties properties,
      ShutdownCoordinator shutdownCoordinator) {
    var jp = properties.journal();
    var limits =
        new JournalLimits(
            jp.subscription().queueCapacity(),
            jp.maxInactivityTtl(),
            jp.maxEntryTtl(),
            jp.maxRetentionTtl());
    return new DefaultJournalFactory(
        journalSpi,
        codecFactory,
        payloadTransformer,
        notifier,
        limits,
        jp.subscription().pollInterval(),
        properties.subscription().errorAfter(),
        shutdownCoordinator);
  }

  @Bean
  @ConditionalOnBean({MailboxSpi.class, CodecFactory.class, Notifier.class})
  public MailboxFactory mailboxFactory(
      MailboxSpi mailboxSpi,
      CodecFactory codecFactory,
      PayloadTransformer payloadTransformer,
      Notifier notifier,
      SubstrateProperties properties,
      ShutdownCoordinator shutdownCoordinator) {
    return new DefaultMailboxFactory(
        mailboxSpi,
        codecFactory,
        payloadTransformer,
        notifier,
        properties.mailbox().maxTtl(),
        properties.mailbox().subscription().pollInterval(),
        properties.subscription().errorAfter(),
        shutdownCoordinator);
  }

  @Bean(destroyMethod = "close")
  @ConditionalOnBean(AtomSpi.class)
  @ConditionalOnProperty(
      prefix = "substrate.atom.sweep",
      name = "enabled",
      havingValue = "true",
      matchIfMissing = true)
  public Sweeper atomSweeper(AtomSpi atomSpi, SubstrateProperties props) {
    var sweep = props.atom().sweep();
    return new Sweeper(Atom.class, atomSpi, sweep.interval(), sweep.batchSize());
  }

  @Bean(destroyMethod = "close")
  @ConditionalOnBean(JournalSpi.class)
  @ConditionalOnProperty(
      prefix = "substrate.journal.sweep",
      name = "enabled",
      havingValue = "true",
      matchIfMissing = true)
  public Sweeper journalSweeper(JournalSpi journalSpi, SubstrateProperties props) {
    var sweep = props.journal().sweep();
    return new Sweeper(Journal.class, journalSpi, sweep.interval(), sweep.batchSize());
  }

  @Bean(destroyMethod = "close")
  @ConditionalOnBean(MailboxSpi.class)
  @ConditionalOnProperty(
      prefix = "substrate.mailbox.sweep",
      name = "enabled",
      havingValue = "true",
      matchIfMissing = true)
  public Sweeper mailboxSweeper(MailboxSpi mailboxSpi, SubstrateProperties props) {
    var sweep = props.mailbox().sweep();
    return new Sweeper(Mailbox.class, mailboxSpi, sweep.interval(), sweep.batchSize());
  }
}
