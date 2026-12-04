package com.easyacc.hutch.telemetry;

import static com.google.common.truth.Truth.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.easyacc.hutch.core.HutchConsumer;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.impl.OpenTelemetryMetricsCollector;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HutchMetricsTest {
  private final InMemoryMetricReader reader = InMemoryMetricReader.create();
  private SdkMeterProvider provider;
  private HutchMetrics metrics;

  @BeforeEach
  void setUp() {
    provider = SdkMeterProvider.builder().registerMetricReader(reader).build();
    metrics = new HutchMetrics(OpenTelemetrySdk.builder().setMeterProvider(provider).build());
  }

  @AfterEach
  void tearDown() {
    provider.close();
  }

  @Test
  void countsPublishesByResult() {
    // 阶段 1: 混合记录发送成功与失败
    metrics.published("success");
    metrics.published("failure");
    metrics.published("success");

    // 阶段 2: 验证累计值和有限的结果维度
    var data = metric("hutch.publish.count");
    assertThat(data.getUnit()).isEqualTo("{message}");
    assertThat(data.getLongSumData().isMonotonic()).isTrue();
    assertThat(data.getLongSumData().getPoints()).hasSize(2);
    assertThat(counter("hutch.publish.count", result("success"))).isEqualTo(2);
    assertThat(counter("hutch.publish.count", result("failure"))).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"success", "failure", "requeued"})
  void recordsConsumptionResultAndDuration(String result) {
    // 阶段 1: 开始消费后, 并发数增加且没有完成记录
    var started = System.nanoTime();
    var operation = metrics.consume(consumer("worker", "jobs"));
    assertThat(counter("hutch.consume.active", base("worker", "jobs"))).isEqualTo(1);
    assertThat(reader.collectAllMetrics().stream().map(MetricData::getName).toList())
        .doesNotContain("hutch.consume.count");

    // 阶段 2: 结束不同结果的消费, 验证计数和耗时使用相同属性
    try (operation) {
      switch (result) {
        case "failure" -> operation.fail();
        case "requeued" -> operation.requeued();
        default -> {}
      }
    }

    var elapsedSeconds = (System.nanoTime() - started) / 1_000_000_000.0;
    var attributes = base("worker", "jobs").toBuilder().put("hutch.result", result).build();
    assertThat(counter("hutch.consume.count", attributes)).isEqualTo(1);
    assertThat(metric("hutch.consume.count").getLongSumData().getPoints()).hasSize(1);
    assertThat(counter("hutch.consume.active", base("worker", "jobs"))).isEqualTo(0);
    assertThat(metric("hutch.consume.active").getLongSumData().isMonotonic()).isFalse();

    var duration = metric("hutch.consume.duration");
    assertThat(duration.getUnit()).isEqualTo("s");
    assertThat(duration.getHistogramData().getPoints()).hasSize(1);

    var point = duration.getHistogramData().getPoints().iterator().next();
    assertThat(point.getAttributes()).isEqualTo(attributes);
    assertThat(point.getCount()).isEqualTo(1);
    assertThat(point.getSum()).isAtLeast(0.0);
    assertThat(point.getSum()).isAtMost(elapsedSeconds);
    assertThat(point.getBoundaries())
        .containsExactly(
            0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 60.0, 300.0)
        .inOrder();
  }

  @Test
  void keepsOverlappingOperationsAndConsumersIndependent() {
    // 阶段 1: 同一 consumer 同时处理两条消息, 另一 consumer 独立处理
    var first = consumer("first", "first_jobs");
    var second = consumer("second", "second_jobs");
    try (var success = metrics.consume(first);
        var requeued = metrics.consume(second)) {
      try (var failure = metrics.consume(first)) {
        failure.fail();
        assertThat(counter("hutch.consume.active", base("first", "first_jobs"))).isEqualTo(2);
        assertThat(counter("hutch.consume.active", base("second", "second_jobs"))).isEqualTo(1);
      }
      assertThat(counter("hutch.consume.active", base("first", "first_jobs"))).isEqualTo(1);
      requeued.requeued();
    }

    // 阶段 2: 各次操作分别完成, 并发数归零且结果互不覆盖
    assertThat(counter("hutch.consume.active", base("first", "first_jobs"))).isEqualTo(0);
    assertThat(counter("hutch.consume.active", base("second", "second_jobs"))).isEqualTo(0);
    assertThat(metric("hutch.consume.count").getLongSumData().getPoints()).hasSize(3);
    assertThat(
            counter(
                "hutch.consume.count",
                base("first", "first_jobs").toBuilder().put("hutch.result", "success").build()))
        .isEqualTo(1);
    assertThat(
            counter(
                "hutch.consume.count",
                base("first", "first_jobs").toBuilder().put("hutch.result", "failure").build()))
        .isEqualTo(1);
    assertThat(
            counter(
                "hutch.consume.count",
                base("second", "second_jobs").toBuilder().put("hutch.result", "requeued").build()))
        .isEqualTo(1);
  }

  @Test
  void countsRetriesByConsumerWithoutStartingConsumption() {
    // 阶段 1: 两个 consumer 分别记录重投与耗尽
    var first = consumer("first", "first_jobs");
    var second = consumer("second", "second_jobs");
    metrics.retryScheduled(first);
    metrics.retryScheduled(first);
    metrics.retryExhausted(first);
    metrics.retryScheduled(second);
    metrics.retryExhausted(second);
    metrics.retryExhausted(second);

    // 阶段 2: 重试属性只包含 consumer 和队列, 不混入消费结果
    assertThat(counter("hutch.retry.scheduled", base("first", "first_jobs"))).isEqualTo(2);
    assertThat(counter("hutch.retry.exhausted", base("first", "first_jobs"))).isEqualTo(1);
    assertThat(counter("hutch.retry.scheduled", base("second", "second_jobs"))).isEqualTo(1);
    assertThat(counter("hutch.retry.exhausted", base("second", "second_jobs"))).isEqualTo(2);
    assertThat(metric("hutch.retry.scheduled").getLongSumData().getPoints()).hasSize(2);
    assertThat(metric("hutch.retry.exhausted").getLongSumData().getPoints()).hasSize(2);

    // 阶段 3: 单独记录重试不会产生消费指标
    assertThat(reader.collectAllMetrics().stream().map(MetricData::getName).toList())
        .containsNoneOf("hutch.consume.active", "hutch.consume.count", "hutch.consume.duration");
  }

  @Test
  void sharesCachedAttributesAcrossConcurrentConsumptionAndRetries() throws Exception {
    // 阶段 1: 多线程同时首次使用同一个 consumer
    var consumer = consumer("worker", "jobs");
    var start = new CountDownLatch(1);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      Callable<Void> task =
          () -> {
            if (!start.await(5, TimeUnit.SECONDS)) {
              throw new AssertionError("等待并发任务启动超时");
            }
            try (var operation = metrics.consume(consumer)) {
              metrics.retryScheduled(consumer);
              metrics.retryExhausted(consumer);
            }
            return null;
          };
      var tasks = List.of(executor.submit(task), executor.submit(task), executor.submit(task));
      start.countDown();
      for (var taskResult : tasks) {
        taskResult.get(5, TimeUnit.SECONDS);
      }
    }

    // 阶段 2: 验证并发累计结果, 固定属性只读取一次
    var attributes = base("worker", "jobs");
    assertThat(counter("hutch.retry.scheduled", attributes)).isEqualTo(3);
    assertThat(counter("hutch.retry.exhausted", attributes)).isEqualTo(3);
    assertThat(counter("hutch.consume.active", attributes)).isEqualTo(0);
    assertThat(
            counter(
                "hutch.consume.count", attributes.toBuilder().put("hutch.result", "success").build()))
        .isEqualTo(3);
    verify(consumer, times(1)).name();
    verify(consumer, times(1)).queue();
  }

  @Test
  void sharesRabbitCollectorBetweenConnectionFactories() {
    var first = new ConnectionFactory();
    var second = new ConnectionFactory();

    metrics.configure(first);
    metrics.configure(second);

    assertThat(first.getMetricsCollector()).isInstanceOf(OpenTelemetryMetricsCollector.class);
    assertThat(second.getMetricsCollector()).isSameInstanceAs(first.getMetricsCollector());
  }

  @Test
  void noopReusesOperationWithoutAccessingConsumerOrFactory() {
    // 阶段 1: 禁用后允许任意次数调用且不访问外部对象
    var consumer = mock(HutchConsumer.class);
    var factory = mock(ConnectionFactory.class);
    var operation = HutchMetrics.NOOP.consume(consumer);
    try (operation) {
      operation.fail();
      operation.requeued();
      HutchMetrics.NOOP.published("success");
      HutchMetrics.NOOP.retryScheduled(consumer);
      HutchMetrics.NOOP.retryExhausted(consumer);
      HutchMetrics.NOOP.configure(factory);
    }

    // 阶段 2: 空操作共享, 不创建消费属性或替换客户端采集器
    assertThat(HutchMetrics.NOOP.consume(consumer)).isSameInstanceAs(operation);
    assertThat(HutchMetrics.NOOP.consume(null)).isSameInstanceAs(operation);
    verifyNoInteractions(consumer, factory);
  }

  private MetricData metric(String name) {
    var data =
        reader.collectAllMetrics().stream()
            .filter(metric -> metric.getName().equals(name))
            .findFirst()
            .orElseThrow(() -> new AssertionError("未采集到指标: " + name));
    assertThat(data.getInstrumentationScopeInfo().getName()).isEqualTo("com.easyacc.hutch");
    return data;
  }

  private long counter(String name, Attributes attributes) {
    return metric(name).getLongSumData().getPoints().stream()
        .filter(point -> point.getAttributes().equals(attributes))
        .mapToLong(LongPointData::getValue)
        .findFirst()
        .orElseThrow(() -> new AssertionError("未采集到指标属性: " + attributes));
  }

  private HutchConsumer consumer(String name, String queue) {
    var consumer = mock(HutchConsumer.class);
    when(consumer.name()).thenReturn(name);
    when(consumer.queue()).thenReturn(queue);
    return consumer;
  }

  private Attributes base(String name, String queue) {
    return Attributes.builder().put("hutch.consumer", name).put("hutch.queue", queue).build();
  }

  private Attributes result(String result) {
    return Attributes.builder().put("hutch.result", result).build();
  }
}
