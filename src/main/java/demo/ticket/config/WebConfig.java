package demo.ticket.config;

import java.time.Clock;

import demo.ticket.common.AccessLogFilter;
import demo.ticket.common.LatencyFilter;
import demo.ticket.common.LatencyStats;
import demo.ticket.common.RequestIdFilter;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

@Configuration(proxyBeanMethods = false)
public class WebConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** 排在所有 filter 最前面，連 Spring Session 與 Security 產生的錯誤回應也帶得到追蹤標頭。 */
    @Bean
    FilterRegistrationBean<RequestIdFilter> requestIdFilter(NodeInfo nodeInfo) {
        FilterRegistrationBean<RequestIdFilter> registration = new FilterRegistrationBean<>(new RequestIdFilter(nodeInfo));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    /** 緊接在追蹤標頭之後，MDC 已有 nodeId、requestId；耗時包含 session、登入檢查與實際處理。 */
    @Bean
    FilterRegistrationBean<AccessLogFilter> accessLogFilter() {
        FilterRegistrationBean<AccessLogFilter> registration = new FilterRegistrationBean<>(new AccessLogFilter());
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
        return registration;
    }

    /** 在存取日誌之內，量到的耗時包含 session、登入檢查與實際處理。 */
    @Bean
    FilterRegistrationBean<LatencyFilter> latencyFilter(LatencyStats stats) {
        FilterRegistrationBean<LatencyFilter> registration = new FilterRegistrationBean<>(new LatencyFilter(stats));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 2);
        registration.addUrlPatterns("/api/reservations", "/api/events", "/api/events/*");
        return registration;
    }
}
