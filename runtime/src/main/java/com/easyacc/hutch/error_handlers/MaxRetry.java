package com.easyacc.hutch.error_handlers;

import com.easyacc.hutch.Hutch;
import com.easyacc.hutch.core.ErrorHandler;
import com.easyacc.hutch.core.HutchConsumer;
import com.easyacc.hutch.core.Message;
import com.easyacc.hutch.core.MessageProperties;
import com.easyacc.hutch.telemetry.HutchTracing;
import com.easyacc.hutch.util.HutchUtils;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;

/** 有限最大次数重试的 ErrorHandler */
@Slf4j
public class MaxRetry implements ErrorHandler {

  /** 获取重试的最大次数 */
  public static long retryCount(MessageProperties props) {
    var xDeath = props.getXDeathHeader();
    if (xDeath == null) {
      return 0;
    }

    var c = 0L;
    for (Map<String, ?> m : xDeath) {
      if (m.get("count") instanceof Long ct) {
        c = ct;
      }
    }
    return c;
  }

  /** 根据 retryCount 计算重试时间: 3s, 5s, 11s... */
  long backoffDelay(long retryCount) {
    return (long) (Math.pow(3, retryCount) + 2) * 1000;
  }

  @Override
  public void handle(HutchConsumer hc, Message msg, Exception ex) {
    // 阶段 1: 重试检查
    var props = msg.getMessageProperties();
    var count = retryCount(props);

    // 阶段 2: 未达上限则将消息重新发送到延时 exchange
    if (count < hc.maxRetry()) {
      var rk = hc.routingKey();
      var delayInMs = backoffDelay(count);
      var basicProps = Hutch.convertToDelayProps(rk, props, delayInMs);

      var submitted =
          Hutch.deliver(
              Hutch.HUTCH_SCHEDULE_EXCHANGE,
              HutchUtils.delayRoutingKey(delayInMs),
              basicProps,
              msg.getBody());
      // 发送调用成功返回后才算已安排重试
      if (submitted) {
        HutchTracing.markRetryScheduled();
        hc.cc()
            .debug(
                "publish with delay {} using routing_key {} and origin routing_key: {}",
                basicProps.getExpiration(),
                HutchUtils.delayRoutingKey(delayInMs),
                rk);
      }
      return;
    }

    // 阶段 3: 达到上限, 丢弃消息
    HutchTracing.markRetryExhausted();
    hc.cc().info("message retry count ({}) reach max ({}), ignore message", count, hc.maxRetry());
  }
}
