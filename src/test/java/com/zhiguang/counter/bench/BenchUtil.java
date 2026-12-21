package com.zhiguang.counter.bench;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** 压测小工具：并发起跑、分位统计、CSV 落盘。只用于测试，不进主代码。 */
public final class BenchUtil {

    private BenchUtil() {
    }

    public record Stats(int n, double avgMs, double p50Ms, double p95Ms, double p99Ms,
                        double maxMs, long wallMs, double throughput) {
        public String line() {
            return String.format("n=%d avg=%.2fms p50=%.2fms p95=%.2fms p99=%.2fms max=%.2fms wall=%dms throughput=%.0f/s",
                    n, avgMs, p50Ms, p95Ms, p99Ms, maxMs, wallMs, throughput);
        }
    }

    public record RunSummary(long wallMs, List<String> errors) {
    }

    @FunctionalInterface
    public interface IndexedTask {
        void run(int index) throws Exception;
    }

    /**
     * 所有线程就位后同时起跑（CountDownLatch barrier），等全部结束返回总墙钟时间和异常列表。
     * 单次操作延迟由调用方在 task 内自行计时。
     */
    public static RunSummary runThreads(int threads, IndexedTask task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<String> errors = Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < threads; i++) {
            final int idx = i;
            pool.submit(() -> {
                ready.countDown();
                try {
                    go.await();
                    task.run(idx);
                } catch (Throwable t) {
                    errors.add(t.getClass().getSimpleName() + ": " + t.getMessage());
                }
            });
        }
        ready.await();
        long t0 = System.nanoTime();
        go.countDown();
        pool.shutdown();
        if (!pool.awaitTermination(5, TimeUnit.MINUTES)) {
            pool.shutdownNow();
            errors.add("TIMEOUT: 线程池 5 分钟未结束");
        }
        long wallMs = (System.nanoTime() - t0) / 1_000_000;
        return new RunSummary(wallMs, errors);
    }

    public static Stats stats(Collection<Double> latencies, long wallMs) {
        List<Double> sorted = new ArrayList<>(latencies);
        Collections.sort(sorted);
        int n = sorted.size();
        if (n == 0) {
            return new Stats(0, 0, 0, 0, 0, 0, wallMs, 0);
        }
        double sum = 0;
        for (double v : sorted) sum += v;
        double avg = sum / n;
        double p50 = percentile(sorted, 0.50);
        double p95 = percentile(sorted, 0.95);
        double p99 = percentile(sorted, 0.99);
        double max = sorted.get(n - 1);
        double throughput = wallMs > 0 ? n * 1000.0 / wallMs : 0;
        return new Stats(n, avg, p50, p95, p99, max, wallMs, throughput);
    }

    private static double percentile(List<Double> sorted, double p) {
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        idx = Math.max(0, Math.min(sorted.size() - 1, idx));
        return sorted.get(idx);
    }

    public static double median(List<Double> values) {
        List<Double> copy = new ArrayList<>(values);
        Collections.sort(copy);
        if (copy.isEmpty()) return 0;
        int mid = copy.size() / 2;
        return copy.size() % 2 == 1 ? copy.get(mid) : (copy.get(mid - 1) + copy.get(mid)) / 2.0;
    }

    /** 原始数据落盘到 docs/test-results/counter/raw/ */
    public static void writeCsv(String fileName, String header, List<String> rows) {
        Path dir = Path.of(System.getProperty("user.dir"), "docs", "test-results", "counter", "raw");
        try {
            Files.createDirectories(dir);
            List<String> lines = new ArrayList<>(rows.size() + 1);
            lines.add(header);
            lines.addAll(rows);
            Files.write(dir.resolve(fileName), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("写 CSV 失败: " + fileName, e);
        }
    }
}
