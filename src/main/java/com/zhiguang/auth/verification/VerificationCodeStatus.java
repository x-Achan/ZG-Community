package com.zhiguang.auth.verification;

public enum VerificationCodeStatus {
    /** 成功 */
    SUCCESS,
    /** 找不到 */
    NOT_FOUND,
    /** 过期 */
    EXPIRED,
    /** 不匹配 */
    MISMATCH,
    /** 尝试次数过多 */
    TOO_MANY_ATTEMPTS
}