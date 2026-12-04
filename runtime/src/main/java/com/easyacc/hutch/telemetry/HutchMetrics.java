package com.easyacc.hutch.telemetry;

import com.easyacc.hutch.core.HutchConsumer;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.impl.OpenTelemetryMetricsCollector;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.LongUpDownCounter;
import io.opentelemetry.api.metrics.Meter;
import jakarta.inject.Inject;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** 使用宿主 OTel 采集指标, 不创建或关闭 SDK; RabbitMQ 采集器在整个 CDI 生命周期中共享。 */
public final class HutchMetrics {

  /** 未启用宿主 metrics 时使用的空实现。 */
  public static final HutchMetrics NOOP = new HutchMetrics(OpenTelemetry.noop());
  /** 禁用路径共享的无状态消费操作。 */
  private static final Operation NOOP_OPERATION = new Operation() {};

  /** 按调用结果统计的发送次数。 */
  private final LongCounter published;
  /** 按处理结果统计的消费完成次数。 */
  private final LongCounter consumed;
  /** 消息处理耗时分布, 单位秒。 */
  private final DoubleHistogram duration;
  /** 当前正在处理的消息数。 */
  private final LongUpDownCounter active;
  /** 重投发送调用成功次数。 */
  private final LongCounter retryScheduled;
  /** 消息达到重试上限的次数。 */
  private final LongCounter retryExhausted;
  /** 所有 Hutch 连接共享的 RabbitMQ 客户端采集器。 */
  private final OpenTelemetryMetricsCollector collector;
  /** 随指标 Bean 生命周期保留的 consumer 属性缓存。 */
  private final ConcurrentMap<HutchConsumer, ConsumerAttributes> consumerAttributes =
      new ConcurrentHashMap<>();

  /** 使用宿主 OTel 初始化业务仪表与共享客户端采集器。 */
  @Inject
  public HutchMetrics(OpenTelemetry telemetry) {
    // 阶段 1: 所有业务仪表使用 Hutch 自己的 instrumentation scope
    var meter = telemetry.getMeter("com.easyacc.hutch");
    published = counter(meter, "hutch.publish.count", "消息发送调用次数, 成功仅表示 basicPublish 正常返回");
    consumed = counter(meter, "hutch.consume.count", "消息处理完成次数, 区分业务成功、失败与停止时退回");
    duration =
        meter
            .histogramBuilder("hutch.consume.duration")
            .setUnit("s")
            .setDescription("消息处理耗时, 包含错误处理及收尾")
            .setExplicitBucketBoundariesAdvice(
                List.of(
                    0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 60.0,
                    300.0))
            .build();
    active =
        meter
            .upDownCounterBuilder("hutch.consume.active")
            .setUnit("{message}")
            .setDescription("当前正在处理的消息数")
            .build();
    retryScheduled = counter(meter, "hutch.retry.scheduled", "重投发送调用成功次数, 不代表 broker confirm");
    retryExhausted = counter(meter, "hutch.retry.exhausted", "消息达到重试上限的次数");

    // 阶段 2: 共享客户端指标, 避免为每个连接重复注册 gauge 回调
    collector = new OpenTelemetryMetricsCollector(telemetry);
  }

  /** 创建以消息数为单位的计数器。 */
  private static LongCounter counter(Meter meter, String name, String description) {
    return meter.counterBuilder(name).setUnit("{message}").setDescription(description).build();
  }

  /** 为连接工厂设置共享采集器, 禁用时跳过。 */
  public void configure(ConnectionFactory factory) {
    if (this != NOOP) {
      factory.setMetricsCollector(collector);
    }
  }

  /** 按结果记录一次发送调用。 */
  public void published(String result) {
    if (this != NOOP) {
      published.add(1, Attributes.builder().put("hutch.result", result).build());
    }
  }

  /** 开始一次消费测量, 禁用时返回共享空操作。 */
  public Operation consume(HutchConsumer consumer) {
    // 阶段 1: 禁用时复用无状态空操作, 不访问 consumer、不分配属性或读取时钟
    if (this == NOOP) {
      return NOOP_OPERATION;
    }

    // 阶段 2: 复用 consumer 的固定属性, 仅创建本次消费的测量状态
    return new MeasuredOperation(attributes(consumer));
  }

  /** 记录一次重投发送调用成功。 */
  public void retryScheduled(HutchConsumer consumer) {
    if (this != NOOP) {
      retryScheduled.add(1, attributes(consumer).base);
    }
  }

  /** 记录一次消息重试耗尽。 */
  public void retryExhausted(HutchConsumer consumer) {
    if (this != NOOP) {
      retryExhausted.add(1, attributes(consumer).base);
    }
  }

  /** 按 consumer 缓存并发共享的不可变属性。 */
  private ConsumerAttributes attributes(HutchConsumer consumer) {
    return consumerAttributes.computeIfAbsent(consumer, ConsumerAttributes::new);
  }

  /** 每个 consumer 仅构造一次固定属性与所有完成结果属性, 供并发消费和重试共享。 */
  private static final class ConsumerAttributes {
    /** consumer 名称与队列属性, 用于并发数和重试指标。 */
    private final Attributes base;
    /** 固定属性加成功结果。 */
    private final Attributes success;
    /** 固定属性加失败结果。 */
    private final Attributes failure;
    /** 固定属性加停止退回结果。 */
    private final Attributes requeued;

    /** 预生成固定属性及各结果属性。 */
    private ConsumerAttributes(HutchConsumer consumer) {
      // 阶段 1: consumer 名称和队列只在首次使用时计算
      base =
          Attributes.builder()
              .put("hutch.consumer", consumer.name())
              .put("hutch.queue", consumer.queue())
              .build();

      // 阶段 2: 预先生成不可变结果属性, 消费结束时直接复用
      success = base.toBuilder().put("hutch.result", "success").build();
      failure = base.toBuilder().put("hutch.result", "failure").build();
      requeued = base.toBuilder().put("hutch.result", "requeued").build();
    }
  }

  /** 默认行为为空操作, 可由所有禁用路径安全共享。 */
  public interface Operation extends AutoCloseable {
    /** 标记本次消费失败。 */
    default void fail() {}

    /** 标记本次消费走停止退回路径。 */
    default void requeued() {}

    /** 结束测量, 记录结果与耗时。 */
    @Override
    default void close() {}
  }

  /** 一次消息处理独立记录结果, 不受 tracing 开关、采样或异常是否向外抛出影响。 */
  private final class MeasuredOperation implements Operation {
    /** 本次消费所属 consumer 的共享属性。 */
    private final ConsumerAttributes attributes;
    /** 用于计算耗时的单调时钟起点, 单位纳秒。 */
    private final long started = System.nanoTime();
    /** 当前结果对应的缓存属性, 默认成功。 */
    private Attributes completed;

    /** 复用缓存属性并增加正在处理的消息数。 */
    private MeasuredOperation(ConsumerAttributes attributes) {
      this.attributes = attributes;
      completed = attributes.success;
      active.add(1, attributes.base);
    }

    /** 切换到缓存的失败结果属性。 */
    @Override
    public void fail() {
      completed = attributes.failure;
    }

    /** 切换到缓存的停止退回属性。 */
    @Override
    public void requeued() {
      completed = attributes.requeued;
    }

    /** 减少并发数并记录本次消费结果与耗时。 */
    @Override
    public void close() {
      // 阶段 1: 并发数只按 consumer 维度配对增减
      active.add(-1, attributes.base);

      // 阶段 2: 复用带结果维度的属性, 不再逐条构造
      consumed.add(1, completed);
      duration.record((System.nanoTime() - started) / 1_000_000_000.0, completed);
    }
  }
}
