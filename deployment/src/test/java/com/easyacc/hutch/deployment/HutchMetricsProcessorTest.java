package com.easyacc.hutch.deployment;

import static com.google.common.truth.Truth.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.easyacc.hutch.config.HutchConfig;
import com.easyacc.hutch.telemetry.HutchMetrics;
import io.quarkus.arc.processor.DotNames;
import io.quarkus.deployment.Capabilities;
import io.quarkus.deployment.Capability;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.util.HashSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class HutchMetricsProcessorTest {
  @ParameterizedTest
  @CsvSource({
    "true, true, true",
    "true, true, false",
    "true, false, true",
    "true, false, false",
    "false, true, true",
    "false, true, false",
    "false, false, true",
    "false, false, false"
  })
  void registersMetricsOnlyWhenEnabledAndSupported(
      boolean enabled, boolean supported, boolean tracingEnabled) {
    // 阶段 1: 分别配置 metrics 开关、宿主能力和 tracing
    var config = mock(HutchConfig.class);
    when(config.metricsEnabled()).thenReturn(enabled);
    when(config.tracingEnabled()).thenReturn(tracingEnabled);
    var capabilities = new HashSet<String>();
    if (supported) {
      capabilities.add(Capability.OPENTELEMETRY_METRICS);
    }
    if (tracingEnabled) {
      capabilities.add(Capability.OPENTELEMETRY_TRACER);
    }

    // 阶段 2: metrics 只由自身开关与能力决定, Bean 在整个容器中共享
    var bean = new HutchProcessor().metrics(new Capabilities(capabilities), config);
    if (enabled && supported) {
      assertThat(bean).isNotNull();
      assertThat(bean.getBeanClasses()).containsExactly(HutchMetrics.class.getName());
      assertThat(bean.getDefaultScope()).isEqualTo(DotNames.SINGLETON);
      assertThat(bean.isRemovable()).isFalse();
    } else {
      assertThat(bean).isNull();
    }
  }

  @Test
  void enablesMetricsByDefault() {
    var config = new SmallRyeConfigBuilder().withMapping(HutchConfig.class).build();

    assertThat(config.getConfigMapping(HutchConfig.class).metricsEnabled()).isTrue();
  }

  @Test
  void disablesMetricsWithDocumentedConfigKey() {
    var config =
        new SmallRyeConfigBuilder()
            .withMapping(HutchConfig.class)
            .withDefaultValue("quarkus.hutch.metrics.enabled", "false")
            .build();

    assertThat(config.getConfigMapping(HutchConfig.class).metricsEnabled()).isFalse();
    assertThat(config.getConfigMapping(HutchConfig.class).tracingEnabled()).isTrue();
  }
}
