package com.easyacc.hutch.telemetry;

import io.opentelemetry.api.OpenTelemetry;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

/** 仅在宿主具有 OTel tracing capability 时注册，不创建或关闭宿主 SDK。 */
public record HutchTelemetryProvider(HutchTracing tracing) {

  @Inject
  public HutchTelemetryProvider(Instance<OpenTelemetry> telemetry) {
    // 宿主未提供 SDK 时使用空实现; 存在多个实现时直接抛错, 避免静默丢失 tracing
    this(telemetry.isUnsatisfied() ? HutchTracing.NOOP : new HutchTracing(telemetry.get()));
  }
}
