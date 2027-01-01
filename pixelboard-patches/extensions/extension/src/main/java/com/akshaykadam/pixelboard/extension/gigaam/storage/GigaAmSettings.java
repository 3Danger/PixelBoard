package com.akshaykadam.pixelboard.extension.gigaam.storage;

import android.content.Context;
import android.content.SharedPreferences;

import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog;
import com.akshaykadam.pixelboard.extension.settings.GboardPatchesSettings;

import java.util.Map;

/** Persistent settings for the offline GigaAM voice input backend. */
public final class GigaAmSettings {
    public static final String PREF_KEY_GIGAAM_SELECTED = "pref_gigaam_v4_selected";
    public static final String PREF_KEY_GIGAAM_IDLE_UNLOAD_MINUTES =
            "pref_gigaam_v4_idle_unload_minutes";
    public static final String PREF_KEY_GIGAAM_MODEL_ID = "pref_gigaam_model_id";

    public static final boolean DEFAULT_GIGAAM_SELECTED = false;
    public static final int DEFAULT_IDLE_UNLOAD_MINUTES = 5;
    public static final int[] ALLOWED_IDLE_UNLOAD_MINUTES = {0, 1, 2, 5, 10, 30};

    private GigaAmSettings() {
    }

    public static boolean isGigaAmSelected(Context context) {
        if (context == null) {
            return DEFAULT_GIGAAM_SELECTED;
        }
        try {
            return isGigaAmSelected(GboardPatchesSettings.preferences(context));
        } catch (Throwable ignored) {
            return DEFAULT_GIGAAM_SELECTED;
        }
    }

    public static boolean isGigaAmSelected(SharedPreferences preferences) {
        if (preferences == null) {
            return DEFAULT_GIGAAM_SELECTED;
        }
        Map<String, ?> values = preferences.getAll();
        Object raw = values.get(PREF_KEY_GIGAAM_SELECTED);
        if (raw instanceof Boolean) {
            return ((Boolean) raw).booleanValue();
        }
        if (raw instanceof String) {
            if ("true".equalsIgnoreCase((String) raw)) {
                return true;
            }
            if ("false".equalsIgnoreCase((String) raw)) {
                return false;
            }
        }
        return DEFAULT_GIGAAM_SELECTED;
    }

    public static boolean setGigaAmSelected(Context context, boolean selected) {
        if (context == null) {
            return false;
        }
        return setGigaAmSelected(GboardPatchesSettings.preferences(context), selected);
    }

    public static boolean setGigaAmSelected(SharedPreferences preferences, boolean selected) {
        if (preferences == null) {
            return false;
        }
        return preferences.edit().putBoolean(PREF_KEY_GIGAAM_SELECTED, selected).commit();
    }

    public static int readIdleUnloadMinutes(Context context) {
        if (context == null) {
            return DEFAULT_IDLE_UNLOAD_MINUTES;
        }
        try {
            return readIdleUnloadMinutes(GboardPatchesSettings.preferences(context));
        } catch (Throwable ignored) {
            return DEFAULT_IDLE_UNLOAD_MINUTES;
        }
    }

    public static int readIdleUnloadMinutes(SharedPreferences preferences) {
        if (preferences == null) {
            return DEFAULT_IDLE_UNLOAD_MINUTES;
        }
        Object raw = preferences.getAll().get(PREF_KEY_GIGAAM_IDLE_UNLOAD_MINUTES);
        int parsed = DEFAULT_IDLE_UNLOAD_MINUTES;
        if (raw instanceof Integer) {
            parsed = ((Integer) raw).intValue();
        } else if (raw instanceof Long) {
            long value = ((Long) raw).longValue();
            if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE) {
                parsed = (int) value;
            }
        } else if (raw instanceof String) {
            try {
                parsed = Integer.parseInt(((String) raw).trim());
            } catch (NumberFormatException ignored) {
                return DEFAULT_IDLE_UNLOAD_MINUTES;
            }
        } else {
            return DEFAULT_IDLE_UNLOAD_MINUTES;
        }
        return sanitizeIdleUnloadMinutes(parsed);
    }

    public static boolean writeIdleUnloadMinutes(Context context, int minutes) {
        if (context == null) {
            return false;
        }
        return writeIdleUnloadMinutes(GboardPatchesSettings.preferences(context), minutes);
    }

    public static boolean writeIdleUnloadMinutes(SharedPreferences preferences, int minutes) {
        if (preferences == null) {
            return false;
        }
        int sanitized = sanitizeIdleUnloadMinutes(minutes);
        return preferences.edit()
                .putInt(PREF_KEY_GIGAAM_IDLE_UNLOAD_MINUTES, sanitized)
                .commit();
    }

    public static int sanitizeIdleUnloadMinutes(int minutes) {
        for (int allowed : ALLOWED_IDLE_UNLOAD_MINUTES) {
            if (allowed == minutes) {
                return minutes;
            }
        }
        return DEFAULT_IDLE_UNLOAD_MINUTES;
    }

    public static String readSelectedModelId(Context context) {
        if (context == null) {
            return GigaAmModelCatalog.DEFAULT_MODEL_ID;
        }
        try {
            return readSelectedModelId(GboardPatchesSettings.preferences(context));
        } catch (Throwable ignored) {
            return GigaAmModelCatalog.DEFAULT_MODEL_ID;
        }
    }

    public static String readSelectedModelId(SharedPreferences preferences) {
        if (preferences == null) {
            return GigaAmModelCatalog.DEFAULT_MODEL_ID;
        }
        Object raw = preferences.getAll().get(PREF_KEY_GIGAAM_MODEL_ID);
        if (raw instanceof String) {
            return GigaAmModelCatalog.resolveProfileOrDefault(((String) raw).trim()).getId();
        }
        return GigaAmModelCatalog.DEFAULT_MODEL_ID;
    }

    public static boolean writeSelectedModelId(Context context, String modelId) {
        if (context == null) {
            return false;
        }
        return writeSelectedModelId(GboardPatchesSettings.preferences(context), modelId);
    }

    public static boolean writeSelectedModelId(SharedPreferences preferences, String modelId) {
        if (preferences == null) {
            return false;
        }
        String sanitized = GigaAmModelCatalog.resolveProfileOrDefault(
                modelId == null ? null : modelId.trim()).getId();
        return preferences.edit()
                .putString(PREF_KEY_GIGAAM_MODEL_ID, sanitized)
                .commit();
    }
}
