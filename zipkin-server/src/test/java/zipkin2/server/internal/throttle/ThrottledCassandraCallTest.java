/*
 * Copyright The OpenZipkin Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package zipkin2.server.internal.throttle;

import com.datastax.oss.driver.api.core.cql.AsyncResultSet;
import com.datastax.oss.driver.api.core.metadata.Node;
import com.datastax.oss.driver.api.core.servererrors.DefaultWriteType;
import com.datastax.oss.driver.api.core.servererrors.WriteTimeoutException;
import com.linecorp.armeria.common.metric.NoopMeterRegistry;
import com.netflix.concurrency.limits.Limiter;
import com.netflix.concurrency.limits.Limiter.Listener;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import zipkin2.Call;
import zipkin2.Callback;
import zipkin2.storage.cassandra.internal.call.ResultSetFutureCall;

import static com.datastax.oss.driver.api.core.DefaultConsistencyLevel.LOCAL_ONE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A Cassandra call's over-capacity error, delivered through enqueue, reports a drop to the limiter. */
class ThrottledCassandraCallTest {
  ExecutorService executor = Executors.newSingleThreadExecutor();
  LimiterMetrics limiterMetrics = new LimiterMetrics(NoopMeterRegistry.get());

  @AfterEach void shutdownExecutor() {
    executor.shutdown();
  }

  @Test void enqueue_reportsDrop_whenCassandraWriteTimesOut() throws Exception {
    CompletableFuture<AsyncResultSet> driverFuture = new CompletableFuture<>();
    ResultSetFutureCall<Void> insert = new ResultSetFutureCall<>() {
      @Override protected CompletionStage<AsyncResultSet> newCompletionStage() {
        return driverFuture;
      }

      @Override public Call<Void> clone() {
        return null;
      }

      @Override public Void map(AsyncResultSet input) {
        return null;
      }
    };

    Listener listener = mock(Listener.class);
    Limiter<Void> limiter = mock(Limiter.class);
    when(limiter.acquire(any())).thenReturn(Optional.of(listener));

    ThrottledCall throttle = new ThrottledCall(insert, executor, limiter, limiterMetrics,
      ResultSetFutureCall::isOverCapacity);

    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> delivered = new AtomicReference<>();
    throttle.enqueue(new Callback<Void>() {
      @Override public void onSuccess(Void value) {
        done.countDown();
      }

      @Override public void onError(Throwable t) {
        delivered.set(t);
        done.countDown();
      }
    });

    // the driver completes its stage with the server error itself (CqlRequestHandler.setFinalError)
    WriteTimeoutException timeout =
      new WriteTimeoutException(mock(Node.class), LOCAL_ONE, 0, 1, DefaultWriteType.SIMPLE);
    driverFuture.completeExceptionally(timeout);

    assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(delivered.get()).isSameAs(timeout);
    verify(listener).onDropped();
    verify(listener, never()).onIgnore();
  }
}
