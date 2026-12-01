package com.LiquidVivo.xposed.hooks.launcher;

import java.util.function.Function;

/** RemoteViews can place a material ImageView beside, rather than above, its content. */
public final class WidgetContentScope {
    private WidgetContentScope() {}

    /** Candidates must already be restricted to active plates in the same widget host. */
    public static <T> T siblingOwner(T content, Iterable<T> backgrounds, Function<T, T> parent) {
        T scope = content;
        for (int depth = 0; scope != null && depth < 24; depth++, scope = parent.apply(scope)) {
            for (T background : backgrounds) {
                if (background != content && parent.apply(background) == scope) return background;
            }
        }
        return null;
    }
}
