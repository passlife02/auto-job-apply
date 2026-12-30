package com.getjobs.worker.boss;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;

/**
 * Boss 每日投递计数器（按自然日持久化到 db/boss-daily-count.txt）。
 * <p>
 * 用户要求：Boss 每天最多投递约 120 个岗位，避免触发风控封号；重启应用后计数不丢。
 * 文件格式：{@code yyyy-MM-dd 计数}，跨天自动从 0 开始。
 */
public final class BossDailyCounter {
    private static final Path FILE = Paths.get("db", "boss-daily-count.txt");

    private BossDailyCounter() {
    }

    private static String today() {
        return LocalDate.now().toString();
    }

    private static int readCountForToday() {
        try {
            if (!Files.exists(FILE)) {
                return 0;
            }
            String content = Files.readString(FILE, StandardCharsets.UTF_8).trim();
            String[] parts = content.split("\\s+");
            if (parts.length >= 2 && today().equals(parts[0])) {
                return Integer.parseInt(parts[1].trim());
            }
        } catch (Exception ignored) {
        }
        return 0;
    }

    private static void write(int count) {
        try {
            Path parent = FILE.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(FILE, today() + " " + count, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
    }

    /** 今日已投递数量（跨天自动归零）。 */
    public static synchronized int getTodayCount() {
        return readCountForToday();
    }

    /** 今日计数 +1 并返回新值。 */
    public static synchronized int incrementToday() {
        int count = readCountForToday() + 1;
        write(count);
        return count;
    }
}
