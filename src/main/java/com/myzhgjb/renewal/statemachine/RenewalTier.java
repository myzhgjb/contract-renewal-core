package com.myzhgjb.renewal.statemachine;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

/**
 * 到期预警分级。
 *
 * <p>90 / 60 / 30 / 7 天四档，外加"已过期"。分级不是展示用的颜色，
 * 而是驱动提醒节奏的输入：只有进入更紧急的一档才发起新一轮提醒，
 * 避免每天定时任务都重复骚扰客户。</p>
 */
public enum RenewalTier {

    NONE("无预警", 0, "gray", 9999),
    T90("90 天预警", 1, "blue", 90),
    T60("60 天预警", 2, "blue", 60),
    T30("30 天预警", 3, "amber", 30),
    T7("7 天预警", 4, "red", 7),
    OVERDUE("已过期", 5, "red", -1);

    private final String label;
    private final int urgentLevel;
    private final String color;
    private final int threshold;

    RenewalTier(String label, int urgentLevel, String color, int threshold) {
        this.label = label;
        this.urgentLevel = urgentLevel;
        this.color = color;
        this.threshold = threshold;
    }

    public String label() { return label; }
    public int urgentLevel() { return urgentLevel; }
    public String color() { return color; }
    public int threshold() { return threshold; }

    /** 按到期日计算预警档位。 */
    public static RenewalTier of(LocalDate expiry, LocalDate today) {
        if (expiry == null) {
            return NONE;
        }
        long days = ChronoUnit.DAYS.between(today, expiry);
        if (days < 0) {
            return OVERDUE;
        }
        if (days <= 7) {
            return T7;
        }
        if (days <= 30) {
            return T30;
        }
        if (days <= 60) {
            return T60;
        }
        if (days <= 90) {
            return T90;
        }
        return NONE;
    }

    public static RenewalTier ofName(String name) {
        if (name == null || name.isBlank()) {
            return NONE;
        }
        try {
            return valueOf(name);
        } catch (IllegalArgumentException e) {
            return NONE;
        }
    }

    public boolean isWarning() {
        return this != NONE;
    }
}
