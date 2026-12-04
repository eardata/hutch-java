package com.easyacc.hutch.telemetry;

import com.easyacc.hutch.config.HutchConfig;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdkBuilder;
import io.quarkus.opentelemetry.runtime.AutoConfiguredOpenTelemetrySdkBuilderCustomizer;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.ConfigProvider;

/** 由 HutchProcessor 注册的 CDI Bean: 装饰宿主已有采样器, 不创建额外的 SDK 或 exporter。 */
public final class HutchSamplingCustomizer
    implements AutoConfiguredOpenTelemetrySdkBuilderCustomizer {

  private final HutchConfig config;

  @Inject
  public HutchSamplingCustomizer(HutchConfig config) {
    this.config = config;
  }

  @Override
  public void customize(AutoConfiguredOpenTelemetrySdkBuilder builder) {
    // 阶段 1: 宿主关闭 traces 时保持宿主行为, 避免 hutch 采样率把已关闭的链路重新打开
    if (!ConfigProvider.getConfig()
        .getOptionalValue("quarkus.otel.traces.enabled", Boolean.class)
        .orElse(true)) {
      return;
    }

    // 阶段 2: 配置了独立比例时才装饰宿主采样器, 未配置则保持宿主策略
    config
        .tracingSampleRate()
        .ifPresent(rate ->
            builder.addSamplerCustomizer((host, properties) -> new HutchSampler(host, rate)));
  }
}
