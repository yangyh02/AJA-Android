package io.github.yangyh02.aja;

/** Startup can request a grant, but has no authority to start a task. */
enum SetupPermission {
    OFFLINE, OUTDATED, NEEDS_GRANT, MANAGE, READY;

    static SetupPermission connected(int version, boolean allowed, boolean denied) {
        if (version < 13) return OUTDATED;
        if (allowed) return READY;
        return denied ? MANAGE : NEEDS_GRANT;
    }

    boolean canAsk(boolean virtual, boolean idle, boolean asked, boolean manual) {
        return this == NEEDS_GRANT && virtual && idle && (manual || !asked);
    }
}
