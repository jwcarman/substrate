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
package org.jwcarman.substrate.hazelcast.mailbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.hazelcast.map.ExtendedMapEntry;
import java.util.AbstractMap.SimpleEntry;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jwcarman.substrate.hazelcast.mailbox.DeliverProcessor.Result;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayNameGeneration(ReplaceUnderscores.class)
class DeliverProcessorTest {

  private static final byte[] VALUE = {1};
  private static final byte[] NOTHING = {};

  private final DeliverProcessor processor = new DeliverProcessor(VALUE);

  @Mock private ExtendedMapEntry<String, byte[]> extended;

  @Test
  void a_delivery_keeps_the_expiry_time() {
    when(extended.getValue()).thenReturn(NOTHING);

    assertThat(processor.process(extended)).isEqualTo(Result.DELIVERED);

    verify(extended).setValueWithoutChangingExpiryTime(VALUE);
  }

  @Test
  void a_full_mailbox_keeps_its_value() {
    SimpleEntry<String, byte[]> entry = new SimpleEntry<>("key", new byte[] {2});

    assertThat(processor.process(entry)).isEqualTo(Result.FULL);
    assertThat(entry.getValue()).containsExactly(2);
  }

  @Test
  void a_mailbox_that_is_gone_stays_gone() {
    SimpleEntry<String, byte[]> entry = new SimpleEntry<>("key", null);

    assertThat(processor.process(entry)).isEqualTo(Result.EXPIRED);
    assertThat(entry.getValue()).isNull();
  }

  @Test
  void an_entry_that_would_lose_its_expiry_time_is_refused() {
    SimpleEntry<String, byte[]> entry = new SimpleEntry<>("key", NOTHING);

    assertThatIllegalStateException().isThrownBy(() -> processor.process(entry));
  }
}
