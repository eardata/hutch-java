package com.easyacc.hutch.telemetry;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;
import java.util.List;

/**
 * 采样决策分流器: 消费链路用 hutch 的独立比例, 其他链路完全委托宿主采样器.
 *
 * <p>分流依据是 {@link HutchTracing#CONSUME_TRACE} 标记: 消费入口在 root 上下文打标, 子 span 通过父级上下文继承,
 * 因此一次消费及其内部 span 使用同一套策略, HTTP 等宿主链路不受影响.
 */
final class HutchSampler implements Sampler {

  /** 宿主原有采样器; 非消费链路原样交给它决策 */
  private final Sampler host;

  /** 消费链路采样器; 入口按 trace ID 比例决策, 子 span 跟随父级 */
  private final Sampler tasks;

  HutchSampler(Sampler host, double rate) {
    // 阶段 1: 启动时校验比例, 非法值直接失败, 避免悄悄退化成全量或全关
    if (!Double.isFinite(rate) || rate < 0 || rate > 1) {
      throw new IllegalArgumentException(
          "quarkus.hutch.tracing.sample-rate 必须是 [0, 1] 范围内的有限数值");
    }

    // 阶段 2: 保存宿主采样器, 并构造消费链路采样器(入口按比例, 子 span 跟随父级)
    this.host = host;
    tasks = Sampler.parentBased(samplerOf(rate));
  }

  /**
   * 比例 1 表示全量, 不能交给 traceIdRatioBased: 它会误丢低 64 位为 0x7fffffffffffffff 的合法 trace ID;
   * 其余比例按 trace ID 采样.
   */
  private static Sampler samplerOf(double rate) {
    return rate == 1 ? Sampler.alwaysOn() : Sampler.traceIdRatioBased(rate);
  }

  @Override
  public SamplingResult shouldSample(
      Context parent,
      String traceId,
      String name,
      SpanKind kind,
      Attributes attributes,
      List<LinkData> links) {
    // 阶段 1: 只按标记分流, 不读取其他上下文信息, 保证决策只取决于链路来源
    var sampler = Boolean.TRUE.equals(parent.get(HutchTracing.CONSUME_TRACE)) ? tasks : host;
    return sampler.shouldSample(parent, traceId, name, kind, attributes, links);
  }

  /** 会打印到 SDK 日志, 便于确认实际生效的是哪套策略 */
  @Override
  public String getDescription() {
    return "HutchSampler{tasks=" + tasks.getDescription() + ", host=" + host.getDescription() + "}";
  }
}
