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
package org.jwcarman.substrate.dynamodb;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import software.amazon.awssdk.core.SdkRequest;
import software.amazon.awssdk.core.SdkResponse;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.http.SdkHttpResponse;

/** Watches what a client sends, and spoils single answers. */
public final class Tampering implements ExecutionInterceptor {

  private final List<SdkRequest> requests = new CopyOnWriteArrayList<>();
  private final AtomicReference<Class<? extends SdkRequest>> lost = new AtomicReference<>();
  private final AtomicReference<UnaryOperator<SdkResponse>> change = new AtomicReference<>();
  private final AtomicReference<Consumer<SdkRequest>> before = new AtomicReference<>(_ -> {});

  public List<SdkRequest> requests() {
    return requests;
  }

  /** The next request of a kind is carried out, but its answer is an error. */
  public void loseAnswerTo(Class<? extends SdkRequest> kind) {
    lost.set(kind);
  }

  public boolean hasLostAnswer() {
    return lost.get() == null;
  }

  /** Changes all answers from now on. */
  public void changeAnswers(UnaryOperator<SdkResponse> by) {
    change.set(by);
  }

  /** Does something before each request from now on. */
  public void beforeEach(Consumer<SdkRequest> action) {
    before.set(action);
  }

  @Override
  public void beforeExecution(
      Context.BeforeExecution context, ExecutionAttributes executionAttributes) {
    requests.add(context.request());
    before.get().accept(context.request());
  }

  @Override
  public SdkHttpResponse modifyHttpResponse(
      Context.ModifyHttpResponse context, ExecutionAttributes executionAttributes) {
    Class<? extends SdkRequest> kind = lost.get();
    if (kind != null && kind.isInstance(context.request()) && lost.compareAndSet(kind, null)) {
      return context.httpResponse().toBuilder().statusCode(500).build();
    }
    return context.httpResponse();
  }

  @Override
  public SdkResponse modifyResponse(
      Context.ModifyResponse context, ExecutionAttributes executionAttributes) {
    UnaryOperator<SdkResponse> by = change.get();
    return by == null ? context.response() : by.apply(context.response());
  }
}
