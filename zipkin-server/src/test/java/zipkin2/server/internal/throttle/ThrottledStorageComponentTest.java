/*
 * Copyright The OpenZipkin Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package zipkin2.server.internal.throttle;

import brave.Tracing;
import com.linecorp.armeria.common.metric.NoopMeterRegistry;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import zipkin2.Call;
import zipkin2.Callback;
import zipkin2.Component;
import zipkin2.Span;
import zipkin2.internal.Nullable;
import zipkin2.server.internal.throttle.ThrottledStorageComponent.ThrottledSpanConsumer;
import zipkin2.storage.ForwardingStorageComponent;
import zipkin2.storage.InMemoryStorage;
import zipkin2.storage.SpanConsumer;
import zipkin2.storage.StorageComponent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatExceptionOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class ThrottledStorageComponentTest {
  InMemoryStorage delegate = InMemoryStorage.newBuilder().build();
  @Nullable Tracing tracing;
  NoopMeterRegistry registry = NoopMeterRegistry.get();

  @Test void spanConsumer_isProxied() {
    ThrottledStorageComponent throttle =
      new ThrottledStorageComponent(delegate, registry, tracing, 1, 2, 1);

    assertThat(ThrottledSpanConsumer.class)
      .isSameAs(throttle.spanConsumer().getClass());
  }

  @Test void createComponent_withZeroSizedQueue() {
    int queueSize = 0;
    new ThrottledStorageComponent(delegate, registry, tracing, 1, 2, queueSize);
    // no exception == pass
  }

  @Test void createComponent_withNegativeQueue() {
    assertThatExceptionOfType(IllegalArgumentException.class).isThrownBy(() -> {
      int queueSize = -1;
      new ThrottledStorageComponent(delegate, registry, tracing, 1, 2, queueSize);
    });
  }

  /**
   * The {@code toString()} of {@link Component} implementations appear in health check endpoints.
   * Since these are likely to be exposed in logs and other monitoring tools, care should be taken
   * to ensure {@code toString()} output is a reasonable length and does not contain sensitive
   * information.
   */
  @Test void toStringContainsOnlySummaryInformation() {
    assertThat(new ThrottledStorageComponent(delegate, registry, tracing, 1, 2, 1))
      .hasToString("Throttled{InMemoryStorage{}}");
  }

  @Test void delegatesCheck() {
    StorageComponent mock = mock(StorageComponent.class);

    new ThrottledStorageComponent(mock, registry, tracing, 1, 2, 1).check();
    verify(mock, times(1)).check();
  }

  @Test void limitRisesAboveMinimum_whenStoreKeepsUp() throws Exception {
    GatedStorage storage = new GatedStorage(delegate);
    try (ThrottledStorageComponent throttle =
        new ThrottledStorageComponent(storage, registry, tracing, 10, 50, 200)) {
      assertThat(throttle.limiter.getLimit()).isEqualTo(10);

      // Every write succeeds with 100 outstanding, so the limit (and the pool) should grow.
      assertThat(writeBacklog(throttle, storage, 100, false)).isEqualTo(100);

      int limit = throttle.limiter.getLimit();
      assertThat(limit).isGreaterThan(10);
      assertThat(throttle.executor.getCorePoolSize()).isEqualTo(limit);
      assertThat(throttle.executor.getMaximumPoolSize()).isEqualTo(limit);
    }
  }

  @Test void limitFalls_whenStoreIsOverCapacity() throws Exception {
    GatedStorage storage = new GatedStorage(delegate);
    try (ThrottledStorageComponent throttle =
        new ThrottledStorageComponent(storage, registry, tracing, 10, 50, 200)) {
      assertThat(writeBacklog(throttle, storage, 100, false)).isEqualTo(100);
      int raised = throttle.limiter.getLimit();
      assertThat(raised).isGreaterThan(10);

      // The store now pushes back: each write fails with an over-capacity error.
      assertThat(writeBacklog(throttle, storage, 20, true)).isZero();

      assertThat(throttle.limiter.getLimit()).isLessThan(raised).isEqualTo(10);
      assertThat(throttle.executor.getCorePoolSize()).isEqualTo(10);
      assertThat(throttle.executor.getMaximumPoolSize()).isEqualTo(10);
    }
  }

  /**
   * Queues {@code count} writes while the store is blocked, then lets them all finish. Returns how
   * many succeeded; fails if any write failed other than by the store's over-capacity error.
   */
  static int writeBacklog(ThrottledStorageComponent throttle, GatedStorage storage, int count,
    boolean overCapacity) throws Exception {
    storage.gate = new CountDownLatch(1);
    storage.overCapacity = overCapacity;
    CountDownLatch done = new CountDownLatch(count);
    AtomicInteger succeeded = new AtomicInteger();
    AtomicInteger unexpected = new AtomicInteger();
    Callback<Void> countDown = new Callback<Void>() {
      @Override public void onSuccess(Void value) {
        succeeded.incrementAndGet();
        done.countDown();
      }

      @Override public void onError(Throwable t) {
        if (!overCapacity || !(t instanceof RejectedExecutionException)) {
          unexpected.incrementAndGet();
        }
        done.countDown();
      }
    };
    SpanConsumer consumer = throttle.spanConsumer();
    for (int i = 0; i < count; i++) {
      consumer.accept(List.of()).enqueue(countDown);
    }
    storage.gate.countDown();
    assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(unexpected.get()).isZero();
    return succeeded.get();
  }

  /** A store whose writes wait on a gate, then succeed or report over capacity. */
  static final class GatedStorage extends ForwardingStorageComponent {
    final StorageComponent delegate;
    volatile CountDownLatch gate = new CountDownLatch(0);
    volatile boolean overCapacity;

    GatedStorage(StorageComponent delegate) {
      this.delegate = delegate;
    }

    @Override protected StorageComponent delegate() {
      return delegate;
    }

    @Override public SpanConsumer spanConsumer() {
      return spans -> new GatedCall(this);
    }
  }

  static final class GatedCall extends Call.Base<Void> {
    final GatedStorage storage;

    GatedCall(GatedStorage storage) {
      this.storage = storage;
    }

    @Override protected Void doExecute() {
      throw new UnsupportedOperationException();
    }

    @Override protected void doEnqueue(Callback<Void> callback) {
      try {
        storage.gate.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        callback.onError(e);
        return;
      }
      if (storage.overCapacity) {
        callback.onError(new RejectedExecutionException("over capacity"));
      } else {
        callback.onSuccess(null);
      }
    }

    @Override public Call<Void> clone() {
      return new GatedCall(storage);
    }
  }
}
