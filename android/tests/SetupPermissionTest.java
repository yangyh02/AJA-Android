package io.github.yangyh02.aja;

import static io.github.yangyh02.aja.SetupPermission.*;

public final class SetupPermissionTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) {
        check(connected(12, true, false) == OUTDATED);
        check(connected(13, true, false) == READY);
        check(connected(13, false, true) == MANAGE);
        check(connected(13, false, false) == NEEDS_GRANT);
        for (SetupPermission state : SetupPermission.values()) {
            check(state.canAsk(true, true, false, false) == (state == NEEDS_GRANT));
            check(!state.canAsk(false, true, false, true));
            check(!state.canAsk(true, false, false, false));
            check(!state.canAsk(true, true, true, false));
            check(state.canAsk(true, true, true, true) == (state == NEEDS_GRANT));
        }
        System.out.println("Startup permission rules passed");
    }
}
