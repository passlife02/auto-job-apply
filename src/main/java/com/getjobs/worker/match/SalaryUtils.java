package com.getjobs.worker.match;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 薪资文本解析：把各平台的薪资写法统一折算成「元/月」区间，
 * 用于「最低月薪」硬门槛过滤。
 */
public final class SalaryUtils {

    private SalaryUtils() {
    }

    private static final Pattern RANGE = Pattern.compile("(\\d+(?:\\.\\d+)?)(?:\\s*-\\s*(\\d+(?:\\.\\d+)?))?");
    private static final Pattern YEAR_BONUS = Pattern.compile("\\d+\\s*薪");
    private static final Pattern MONTH_BONUS = Pattern.compile("[·•]\\s*\\d+\\s*薪");

    /**
     * 解析薪资文本，返回 [月薪下限, 月薪上限]（单位：元/月，取整）。
     * 无法解析（如「面议」「不限」）返回 null。
     */
    public static Integer[] parseMonthlyRange(String salaryText) {
        if (salaryText == null) return null;
        String s = salaryText.trim();
        if (s.isEmpty()) return null;
        s = s.replace('　', ' ').replace('－', '-').replace('—', '-').replace('～', '-').replace('~', '-')
                .replace('，', ',').replace('至', '-').replace('到', '-');
        s = s.replaceAll("\\s+", "").toLowerCase();
        if (s.contains("面议") || s.contains("不限") || s.contains("议价")) return null;

        // 去掉“·13薪”“13薪”这类年终奖说明，避免干扰数字提取
        String cleaned = MONTH_BONUS.matcher(s).replaceAll("");
        cleaned = YEAR_BONUS.matcher(cleaned).replaceAll("");

        double unit = 1;
        if (cleaned.contains("万")) unit = 10000;
        else if (cleaned.contains("千") || cleaned.contains("k")) unit = 1000;

        double timeFactor = 1;
        if (cleaned.contains("天") || cleaned.contains("日")) {
            timeFactor = 21.75; // 月计薪天数
        } else if (cleaned.contains("小时") || cleaned.contains("时")) {
            timeFactor = 21.75 * 8;
        } else if (cleaned.contains("年")) {
            timeFactor = 1.0 / 12.0;
        }

        Matcher m = RANGE.matcher(cleaned);
        List<Double> nums = new ArrayList<>();
        while (m.find()) {
            try {
                nums.add(Double.parseDouble(m.group(1)));
                if (m.group(2) != null) nums.add(Double.parseDouble(m.group(2)));
            } catch (NumberFormatException ignore) {
            }
        }
        if (nums.isEmpty()) return null;
        double lo = nums.get(0);
        double hi = nums.size() > 1 ? nums.get(1) : lo;
        if (hi < lo) { double t = lo; lo = hi; hi = t; }
        double monthlyLo = lo * unit * timeFactor;
        double monthlyHi = hi * unit * timeFactor;
        return new Integer[]{(int) Math.round(monthlyLo), (int) Math.round(monthlyHi)};
    }

    /**
     * 解析按「天/日」计价的薪资文本，返回 [日薪下限, 日薪上限]（单位：元/天）。
     * 月薪、时薪、面议等返回 null。
     */
    public static Integer[] parseDailyRange(String salaryText) {
        if (salaryText == null) return null;
        String s = salaryText.trim();
        if (s.isEmpty()) return null;
        s = s.replace('　', ' ').replace('－', '-').replace('—', '-').replace('～', '-').replace('~', '-')
                .replace('，', ',').replace('至', '-').replace('到', '-');
        s = s.replaceAll("\\s+", "").toLowerCase();
        if (s.contains("面议") || s.contains("不限") || s.contains("议价")) return null;
        String cleaned = MONTH_BONUS.matcher(s).replaceAll("");
        cleaned = YEAR_BONUS.matcher(cleaned).replaceAll("");
        if (!(cleaned.contains("天") || cleaned.contains("日"))) return null;
        if (cleaned.contains("小时") || cleaned.contains("时")) return null;

        double unit = 1;
        if (cleaned.contains("万")) unit = 10000;
        else if (cleaned.contains("千") || cleaned.contains("k")) unit = 1000;

        Matcher m = RANGE.matcher(cleaned);
        List<Double> nums = new ArrayList<>();
        while (m.find()) {
            try {
                nums.add(Double.parseDouble(m.group(1)));
                if (m.group(2) != null) nums.add(Double.parseDouble(m.group(2)));
            } catch (NumberFormatException ignore) {
            }
        }
        if (nums.isEmpty()) return null;
        double lo = nums.get(0);
        double hi = nums.size() > 1 ? nums.get(1) : lo;
        if (hi < lo) { double t = lo; lo = hi; hi = t; }
        return new Integer[]{(int) Math.round(lo * unit), (int) Math.round(hi * unit)};
    }
}
