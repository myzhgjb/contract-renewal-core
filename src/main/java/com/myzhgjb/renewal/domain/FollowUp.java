package com.myzhgjb.renewal.domain;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一条跟进记录。
 *
 * @param round    第几轮（同一轮只允许一条系统提醒）
 * @param tier     当时的预警档位（90/60/30/7/过期）
 * @param channel  渠道（电话 / 邮件 / 企微 / 上门）
 * @param result   结果描述
 * @param intent   客户意向（UNKNOWN / POSITIVE / UNDECIDED / NEGATIVE）
 * @param operator 操作人
 * @param at       记录时间
 */
public record FollowUp(int round, String tier, String channel, String result,
                       String intent, String operator, String at) {

    public boolean isSystemReminder() {
        return channel != null && channel.contains("系统");
    }

    public Map<String, Object> toView() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("round", round);
        m.put("tier", tier);
        m.put("channel", channel);
        m.put("result", result);
        m.put("intent", intent);
        m.put("operator", operator);
        m.put("at", at);
        m.put("system", isSystemReminder());
        return m;
    }
}
