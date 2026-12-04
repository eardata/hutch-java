package com.easyacc.hutch.telemetry;

import com.easyacc.hutch.core.HutchConsumer;
import com.easyacc.hutch.core.MessageProperties;
import com.rabbitmq.client.AMQP.BasicProperties;
import com.rabbitmq.client.LongString;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.context.propagation.TextMapSetter;
import io.opentelemetry.instrumentation.api.instrumenter.AttributesExtractor;
import io.opentelemetry.instrumentation.api.instrumenter.Instrumenter;
import io.opentelemetry.instrumentation.api.instrumenter.InstrumenterBuilder;
import io.opentelemetry.instrumentation.api.instrumenter.SpanKindExtractor;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/** 使用宿主 Instrumenter；SDK、ContextStorage 和日志 MDC 均由宿主管理。 */
public final class HutchTracing {

  /** 未接入 tracing 时使用的空实现 */
  public static final HutchTracing NOOP = new HutchTracing();

  private static final ContextKey<Operation> ACTIVE = ContextKey.named("hutch.operation");

  /** 从 MQ 消息头中提取上下文 */
  private static final TextMapGetter<MessageTrace> GETTER =
      new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(MessageTrace carrier) {
          return carrier.headers == null ? Collections.emptyList() : carrier.headers.keySet();
        }

        @Override
        public String get(MessageTrace carrier, String key) {
          Object value = carrier.headers == null ? null : carrier.headers.get(key);
          if (value instanceof String string) {
            return string;
          }
          if (value instanceof LongString string) {
            return new String(string.getBytes(), StandardCharsets.UTF_8);
          }
          return value instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : null;
        }
      };

  /** 把上下文写回 MQ 消息头 */
  private static final TextMapSetter<MessageTrace> SETTER =
      (carrier, key, value) -> carrier.headers.put(key, value);

  private final Instrumenter<MessageTrace, Void> producer;
  private final Instrumenter<MessageTrace, Void> consumer;
  private final TextMapPropagator propagator;

  private HutchTracing() {
    producer = null;
    consumer = null;
    propagator = null;
  }

  public HutchTracing(OpenTelemetry telemetry) {
    // 阶段 1: 传播器负责消息头上下文的提取与注入
    propagator = telemetry.getPropagators().getTextMapPropagator();

    // 阶段 2: 发送与消费各用一个 Instrumenter, span 的创建、状态与结束都交给它
    producer = builder(telemetry).buildProducerInstrumenter(SETTER);
    // 阶段 3: 消费作为新链路入口, 上游 span 仅作为 link 保留
    consumer =
        builder(telemetry)
            .addSpanLinksExtractor((links, parent, request) -> {
              var upstream =
                  Span.fromContext(propagator.extract(Context.root(), request, GETTER))
                      .getSpanContext();
              if (upstream.isValid()) {
                links.addLink(upstream);
              }
            })
            .buildInstrumenter(SpanKindExtractor.alwaysConsumer());
  }

  public Operation publish(String exchange, String routingKey, BasicProperties properties) {
    // 阶段 1: 未接入 tracing 时原样传递消息属性
    if (this == NOOP) {
      return Operation.noopPublish(properties);
    }

    // 阶段 2: 复制 headers 并清掉传播器负责的旧上下文, 不修改调用方的 Map
    var headers = new HashMap<String, Object>();
    if (properties != null && properties.getHeaders() != null) {
      headers.putAll(properties.getHeaders());
    }
    propagator.fields().forEach(headers::remove);

    // 阶段 3: 沿用调用方的 trace, 创建 producer 子 span 并注入消息头
    var request = new MessageTrace(exchange, routingKey, properties, headers, null, null);
    var parent = Context.current();
    // Producer Instrumenter 在 start 时将新 span 的上下文注入 request.headers
    var spanContext =
        producer.shouldStart(parent, request) ? producer.start(parent, request) : null;
    if (spanContext == null) {
      propagator.inject(parent, request, SETTER);
    }

    // 阶段 4: 用替换 headers 后的副本发送, 保留 TTL、消息 ID 等其他属性
    var outgoing =
        (properties == null ? new BasicProperties.Builder() : properties.builder())
            .headers(headers)
            .build();
    var operationContext = spanContext == null ? parent : spanContext;
    return new Operation(producer, request, operationContext, spanContext, outgoing);
  }

  public Operation consume(HutchConsumer hutchConsumer, MessageProperties properties) {
    // 阶段 1: 未接入 tracing 时也不继承线程上的其他任务上下文
    if (this == NOOP) {
      return Operation.noopConsume();
    }

    // 阶段 2: 每次消费从 root 创建独立 trace, 不继承消息或线程上的 trace
    var request =
        new MessageTrace(
            properties.getReceivedExchange(),
            properties.getReceivedRoutingKey(),
            null,
            properties.getHeaders(),
            hutchConsumer,
            properties);
    var parent = Context.root();
    // 阶段 3: 未创建 span 时也保持 root 上下文, 避免回退到上游 trace
    var spanContext =
        consumer.shouldStart(parent, request) ? consumer.start(parent, request) : null;
    var context = spanContext == null ? parent : spanContext;
    return new Operation(consumer, request, context, spanContext, null);
  }

  /** 业务、错误处理器和 ack/nack 的异常也要记录到当前 operation */
  public static void markFailure(Throwable error) {
    active(operation -> operation.fail(error));
  }

  /** 标记当前消费已安排重投 */
  public static void markRetryScheduled() {
    active(operation -> operation.attribute("hutch.retry.scheduled", true));
  }

  /** 标记当前消费的重投次数已用尽 */
  public static void markRetryExhausted() {
    active(operation -> operation.attribute("hutch.retry.exhausted", true));
  }

  /** 只有 tracing 开启且正处于 operation 内时才执行 */
  private static void active(Consumer<Operation> action) {
    var operation = Context.current().get(ACTIVE);
    if (operation != null) {
      action.accept(operation);
    }
  }

  private static InstrumenterBuilder<MessageTrace, Void> builder(OpenTelemetry telemetry) {
    return Instrumenter.<MessageTrace, Void>builder(
            telemetry, "com.easyacc.hutch", HutchTracing::spanName)
        .setErrorCauseExtractor(error -> error)
        .addAttributesExtractor(new MessagingAttributes());
  }

  /** span 名称: 发送用 exchange, 消费用 queue */
  private static String spanName(MessageTrace request) {
    return request.consumer == null
        ? request.exchange + " publish"
        : request.consumer.queue() + " receive";
  }

  /** 一次发送或消费的消息快照 */
  private record MessageTrace(
      String exchange,
      String routingKey,
      BasicProperties properties,
      Map<String, Object> headers,
      HutchConsumer consumer,
      MessageProperties received) {}

  /** 一次发送或消费的 tracing 操作: close 时结束 span 并恢复原上下文 */
  public static final class Operation implements AutoCloseable {
    private final Instrumenter<MessageTrace, Void> instrumenter;
    private final MessageTrace request;

    /** 供 scope 与 ACTIVE 查找使用的当前操作上下文 */
    private final Context context;

    /** 本次 start() 返回的上下文 */
    private final Context spanContext;

    private final BasicProperties properties;
    private final Scope scope;
    private Throwable failure;

    private Operation(
        Instrumenter<MessageTrace, Void> instrumenter,
        MessageTrace request,
        Context context,
        Context spanContext,
        BasicProperties properties) {
      this.instrumenter = instrumenter;
      this.request = request;
      this.spanContext = spanContext;
      this.context = instrumenter == null ? context : context.with(ACTIVE, this);
      this.properties = properties;
      // 建立 scope 后, 业务中的 OTel 调用与日志 MDC 都关联到本次 operation
      this.scope = this.context.makeCurrent();
    }

    /** 未接入 tracing 的发送: 消息属性原样透传 */
    static Operation noopPublish(BasicProperties properties) {
      return new Operation(null, null, Context.current(), null, properties);
    }

    /** 未接入 tracing 的消费: 以 root 为当前上下文 */
    static Operation noopConsume() {
      return new Operation(null, null, Context.root(), null, null);
    }

    /** 发送时实际使用的消息属性 */
    public BasicProperties properties() {
      return properties;
    }

    /** 记录失败原因, 只保留第一个 */
    public void fail(Throwable error) {
      if (spanContext == null) {
        return;
      }
      if (failure == null) {
        failure = error;
      } else if (failure != error) {
        Span.fromContext(spanContext).recordException(error);
      }
    }

    /** 记录布尔属性, 只写入本次创建的 span */
    void attribute(String key, boolean value) {
      if (spanContext != null) {
        Span.fromContext(spanContext).setAttribute(key, value);
      }
    }

    @Override
    public void close() {
      try {
        // 阶段 1: 先恢复上下文, 避免业务线程上的 scope 泄漏
        scope.close();
      } finally {
        // 阶段 2: 只结束 start() 返回的 span
        if (spanContext != null) {
          instrumenter.end(spanContext, request, null, failure);
        }
      }
    }
  }

  /** 消息语义属性; 固定使用这一代字段, 不混用其他版本的属性名 */
  private static final class MessagingAttributes
      implements AttributesExtractor<MessageTrace, Void> {

    @Override
    public void onStart(AttributesBuilder attributes, Context parent, MessageTrace request) {
      var publishing = request.consumer == null;

      // 阶段 1: 发送与消费共用的消息属性
      attributes.put("messaging.system", "rabbitmq");
      attributes.put("messaging.operation", publishing ? "publish" : "receive");
      attributes.put(
          "messaging.destination.name", publishing ? request.exchange : request.consumer.queue());
      if (request.routingKey != null) {
        attributes.put("messaging.rabbitmq.destination.routing_key", request.routingKey);
      }
      if (request.properties != null && request.properties.getMessageId() != null) {
        attributes.put("messaging.message.id", request.properties.getMessageId());
      }

      // 阶段 2: 发送补充 TTL, 消费补充 consumer 与重试次数
      if (publishing) {
        if (request.properties != null && request.properties.getExpiration() != null) {
          attributes.put("hutch.message.expiration_ms", request.properties.getExpiration());
        }
        return;
      }
      attributes.put("hutch.consumer", request.consumer.name());
      attributes.put("hutch.retry.count", request.received.retryCount());
      if (request.exchange != null) {
        attributes.put("hutch.exchange", request.exchange);
      }
      if (request.received.getMessageId() != null) {
        attributes.put("messaging.message.id", request.received.getMessageId());
      }
    }

    @Override
    public void onEnd(
        AttributesBuilder attributes,
        Context context,
        MessageTrace request,
        Void response,
        Throwable error) {
      if (error != null) {
        attributes.put("error.type", error.getClass().getName());
      }
    }
  }
}
