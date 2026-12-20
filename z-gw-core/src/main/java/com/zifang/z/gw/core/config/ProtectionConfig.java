package com.zifang.z.gw.core.config;

/**
 * 网关级统一限流 / 熔断防护配置 — 绑定 {@code zgw.protection.*}。
 *
 * <p>与路由级 {@code RequestRateLimiter} / {@code Hystrix} 不同，这层防护对<b>所有路由</b>
 * 统一生效（含 z-opc 这类没有配置 filters 的默认路由），不需要逐条路由去写。
 * <b>默认关闭</b>（{@link #enabled} = false），开启后按本配置为每条路由维护限流桶与熔断窗口。</p>
 */
public class ProtectionConfig {

    /** 总开关；不显式开启时不影响任何现有路由行为 */
    private boolean enabled = false;

    /** 网关级限流（按 route / ip 等 key 分组） */
    private boolean rateLimitEnabled = true;
    /** tokenBucket | slidingWindow | fixedWindow */
    private String algorithm = "tokenBucket";
    /** 令牌桶补充速率或窗口算法每秒许可数 */
    private int replenishRate = 1000;
    /** 令牌桶容量（突发上限） */
    private int burstCapacity = 2000;
    /** route | ip | header:<name> */
    private String keyResolver = "route";

    /** 网关级熔断（按 route id 分组） */
    private boolean circuitBreakerEnabled = true;
    private int errorThresholdPercentage = 50;
    private int requestVolumeThreshold = 20;
    private long sleepWindowMs = 5000;
    private int windowSize = 10;
    private long windowDurationMs = 1000;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public boolean isRateLimitEnabled() { return rateLimitEnabled; }
    public void setRateLimitEnabled(boolean rateLimitEnabled) { this.rateLimitEnabled = rateLimitEnabled; }
    public String getAlgorithm() { return algorithm; }
    public void setAlgorithm(String algorithm) { this.algorithm = algorithm; }
    public int getReplenishRate() { return replenishRate; }
    public void setReplenishRate(int replenishRate) { this.replenishRate = replenishRate; }
    public int getBurstCapacity() { return burstCapacity; }
    public void setBurstCapacity(int burstCapacity) { this.burstCapacity = burstCapacity; }
    public String getKeyResolver() { return keyResolver; }
    public void setKeyResolver(String keyResolver) { this.keyResolver = keyResolver; }
    public boolean isCircuitBreakerEnabled() { return circuitBreakerEnabled; }
    public void setCircuitBreakerEnabled(boolean circuitBreakerEnabled) { this.circuitBreakerEnabled = circuitBreakerEnabled; }
    public int getErrorThresholdPercentage() { return errorThresholdPercentage; }
    public void setErrorThresholdPercentage(int errorThresholdPercentage) { this.errorThresholdPercentage = errorThresholdPercentage; }
    public int getRequestVolumeThreshold() { return requestVolumeThreshold; }
    public void setRequestVolumeThreshold(int requestVolumeThreshold) { this.requestVolumeThreshold = requestVolumeThreshold; }
    public long getSleepWindowMs() { return sleepWindowMs; }
    public void setSleepWindowMs(long sleepWindowMs) { this.sleepWindowMs = sleepWindowMs; }
    public int getWindowSize() { return windowSize; }
    public void setWindowSize(int windowSize) { this.windowSize = windowSize; }
    public long getWindowDurationMs() { return windowDurationMs; }
    public void setWindowDurationMs(long windowDurationMs) { this.windowDurationMs = windowDurationMs; }
}
