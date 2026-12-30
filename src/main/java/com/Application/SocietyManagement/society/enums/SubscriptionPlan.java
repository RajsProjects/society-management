package com.Application.SocietyManagement.society.enums;

public enum SubscriptionPlan {
    TRIAL,
    STANDARD,   // Single self-serve subscription plan — ₹4,999 / 28 days

    /** @deprecated Legacy tier retained only for historical MongoDB record compatibility. */
    @Deprecated
    BASIC,
    /** @deprecated Legacy tier retained only for historical MongoDB record compatibility. */
    @Deprecated
    GROWTH,
    /** @deprecated Legacy tier retained only for historical MongoDB record compatibility. */
    @Deprecated
    SCALE,
    /** @deprecated Legacy tier retained only for historical MongoDB record compatibility. */
    @Deprecated
    ENTERPRISE
}
