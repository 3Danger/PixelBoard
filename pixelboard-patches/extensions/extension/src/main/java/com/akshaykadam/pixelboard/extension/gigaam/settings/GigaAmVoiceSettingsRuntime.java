package com.akshaykadam.pixelboard.extension.gigaam.settings;

import android.content.Context;
import android.content.Intent;
import android.util.AttributeSet;
import android.util.Log;
import android.view.View;

import com.akshaykadam.pixelboard.extension.R;
import com.akshaykadam.pixelboard.extension.advancedvoice.GboardAdvancedVoiceSettings;
import com.akshaykadam.pixelboard.extension.gigaam.core.GigaAmModelCatalog.ModelProfile;
import com.akshaykadam.pixelboard.extension.gigaam.storage.GigaAmModelManager;
import com.akshaykadam.pixelboard.extension.gigaam.storage.GigaAmModelState;
import com.akshaykadam.pixelboard.extension.gigaam.storage.GigaAmSettings;
import com.akshaykadam.pixelboard.extension.keyboard.GboardAiVoiceSettingsGroupFeature;
import com.akshaykadam.pixelboard.extension.rambler.GboardRamblerSettings;
import com.akshaykadam.pixelboard.extension.settings.GboardPatchesSettings;
import com.akshaykadam.pixelboard.extension.settings.GboardPatchesSettingsActivity;
import com.akshaykadam.pixelboard.extension.settings.GboardSettingsText;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Runtime ABI hooks injecting a 3rd offline GigaAM v4 radio option into Gboard's native
 * {@code VoiceSettingsFragment} across R8 mappings (18.0.3–18.8.4).
 */
public final class GigaAmVoiceSettingsRuntime {
    private static final String TAG = "PixelBoardGigaAm";
    public static final String PREF_KEY_DICTATION_TYPE_GIGAAM = "dictation_type_gigaam";

    private static final Pattern KEY_LIKE_PATTERN = Pattern.compile("^[a-z0-9_.-]+$");
    private static final Map<Class<?>, Method> SET_CHECKED_CACHE =
            new ConcurrentHashMap<Class<?>, Method>();
    private static final Map<Class<?>, Method> ADD_PREFERENCE_CACHE =
            new ConcurrentHashMap<Class<?>, Method>();
    private static final Map<Class<?>, Method> EXTRA_WIDGET_LISTENER_CACHE =
            new ConcurrentHashMap<Class<?>, Method>();
    private static final Map<Class<?>, Method> SET_TITLE_CACHE =
            new ConcurrentHashMap<Class<?>, Method>();
    private static final Map<Class<?>, Method> SET_SUMMARY_CACHE =
            new ConcurrentHashMap<Class<?>, Method>();
    private static final Map<Class<?>, Field> KEY_FIELD_CACHE =
            new ConcurrentHashMap<Class<?>, Field>();
    private static final Map<Class<?>, Field> TITLE_FIELD_CACHE =
            new ConcurrentHashMap<Class<?>, Field>();
    private static final Map<Class<?>, Field> SUMMARY_FIELD_CACHE =
            new ConcurrentHashMap<Class<?>, Field>();
    private static final Map<Class<?>, Field> ORDER_FIELD_CACHE =
            new ConcurrentHashMap<Class<?>, Field>();
    private static final Map<Class<?>, Field> DEPENDENCY_FIELD_CACHE =
            new ConcurrentHashMap<Class<?>, Field>();
    private static volatile WeakReference<Object> lastGigaAmPrefRef =
            new WeakReference<Object>(null);
    private static volatile WeakReference<Object> lastRamblerPrefRef =
            new WeakReference<Object>(null);
    private static volatile WeakReference<Object> lastStandardPrefRef =
            new WeakReference<Object>(null);

    private GigaAmVoiceSettingsRuntime() {
    }

    /**
     * Ensures the GigaAM v4 radio option exists in Gboard's "Dictation type" category, wires its
     * radio click and settings-gear listeners, updates its summary, and syncs checked states.
     */
    public static void onSetupUnifiedLayout(
            Object fragment,
            Object ramblerPref,
            Object standardPref) {
        if (ramblerPref == null) {
            return;
        }
        try {
            Context prefContext = resolveContext(fragment, ramblerPref);
            if (prefContext == null) {
                return;
            }
            Class<?> prefBaseClass = preferenceBaseClass(ramblerPref.getClass());
            if (prefBaseClass == null) {
                return;
            }
            Object parentGroup = findParentGroup(fragment, ramblerPref, prefBaseClass);
            if (parentGroup == null) {
                Log.w(TAG, "Could not locate parent PreferenceGroup for VoiceSettingsFragment");
                return;
            }

            Object gigaAmPref = findExistingGigaAmPref(parentGroup, prefBaseClass);
            boolean newlyCreated = false;
            if (gigaAmPref == null) {
                gigaAmPref = instantiatePreference(prefContext, ramblerPref);
                if (gigaAmPref == null) {
                    Log.w(TAG, "Could not instantiate CustomSelectorWithWidgetPreference");
                    return;
                }
                newlyCreated = true;
                configureNewPreference(
                        prefContext,
                        gigaAmPref,
                        ramblerPref,
                        standardPref,
                        prefBaseClass);
            } else {
                refreshTitleAndSummary(
                        prefContext,
                        gigaAmPref,
                        ramblerPref,
                        standardPref,
                        prefBaseClass,
                        false);
            }

            if (newlyCreated) {
                // Discover setChecked on the detached instance before attaching to hierarchy.
                findSetCheckedMethod(gigaAmPref, ramblerPref, standardPref, prefBaseClass);
                if (!addPreference(parentGroup, gigaAmPref, prefBaseClass)) {
                    Log.w(TAG, "Could not add GigaAM preference to parent PreferenceGroup");
                    return;
                }
            }

            lastGigaAmPrefRef = new WeakReference<Object>(gigaAmPref);
            lastRamblerPrefRef = new WeakReference<Object>(ramblerPref);
            lastStandardPrefRef = new WeakReference<Object>(standardPref);
            wireRadioClickListener(prefContext, gigaAmPref, ramblerPref, standardPref, prefBaseClass);
            wireExtraWidgetListener(prefContext, gigaAmPref, prefBaseClass);
            syncCheckedState(prefContext, gigaAmPref, ramblerPref, standardPref, prefBaseClass);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to setup GigaAM option in VoiceSettingsFragment", t);
        }
    }

    /**
     * Called right after Gboard writes {@code enable_jetson} for Rambler or Standard selection.
     * Clears the GigaAM flag and unchecks the injected radio row.
     */
    public static void onOfficialSelectionWritten(
            Object fragment,
            boolean ramblerSelected,
            Object ramblerPref,
            Object standardPref) {
        try {
            Object anchorPref = ramblerPref != null ? ramblerPref : standardPref;
            Context context = resolveContext(fragment, anchorPref);
            if (context != null) {
                GigaAmSettings.setGigaAmSelected(context, false);
            }
            if (anchorPref == null) {
                return;
            }
            Class<?> prefBaseClass = preferenceBaseClass(anchorPref.getClass());
            if (prefBaseClass == null) {
                return;
            }
            Object gigaAmPref = null;
            Object parentGroup = findParentGroup(fragment, anchorPref, prefBaseClass);
            if (parentGroup != null) {
                gigaAmPref = findExistingGigaAmPref(parentGroup, prefBaseClass);
            }
            if (gigaAmPref == null) {
                Object cachedGigaAm = lastGigaAmPrefRef.get();
                Object cachedRambler = lastRamblerPrefRef.get();
                Object cachedStandard = lastStandardPrefRef.get();
                boolean anchorMatches = (ramblerPref != null && cachedRambler == ramblerPref)
                        || (standardPref != null && cachedStandard == standardPref);
                if (cachedGigaAm != null && anchorMatches) {
                    gigaAmPref = cachedGigaAm;
                }
            }
            if (gigaAmPref != null) {
                setChecked(gigaAmPref, false, ramblerPref, standardPref, prefBaseClass);
            } else {
                Log.w(TAG, "Could not locate GigaAM preference to uncheck after official selection write");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to clear GigaAM selection after official selection write", t);
        }
    }

    /**
     * Builds an intent opening {@link GboardPatchesSettingsActivity} directly to
     * {@link GigaAmVoiceSettingsFeature} with {@link GboardAiVoiceSettingsGroupFeature} on the back
     * stack.
     */
    public static Intent buildSettingsIntent(Context context) {
        if (context == null) {
            return null;
        }
        ArrayList<String> path = new ArrayList<String>();
        path.add(GboardAiVoiceSettingsGroupFeature.class.getName());
        path.add(GigaAmVoiceSettingsFeature.class.getName());
        Intent intent = new Intent(context, GboardPatchesSettingsActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        intent.putStringArrayListExtra(GboardPatchesSettingsActivity.EXTRA_NAVIGATION_PATH, path);
        return intent;
    }

    /** Safely launches the GigaAM settings screen from any context (Activity, IME, gear click). */
    public static void openGigaAmSettings(Context context) {
        if (context == null) {
            return;
        }
        try {
            Intent intent = buildSettingsIntent(context);
            if (intent != null) {
                context.startActivity(intent);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to launch GigaAM settings activity", t);
        }
    }

    public static String formatSelectorSummary(Context context, GigaAmModelState state) {
        ModelProfile profile = GigaAmModelManager.getInstance().selectedProfile(context);
        String shortName = profile.getShortName();
        if (state == null) {
            return GboardSettingsText.format(
                    context,
                    R.string.gboard_patches_gigaam_selector_summary_missing_named,
                    shortName);
        }
        if (state.getStatus() == GigaAmModelState.Status.READY) {
            return GboardSettingsText.format(
                    context,
                    R.string.gboard_patches_gigaam_selector_summary_ready_named,
                    shortName);
        }
        if (state.isBusy()) {
            return GboardSettingsText.format(
                    context,
                    R.string.gboard_patches_gigaam_selector_summary_busy,
                    state.getProgressPercent());
        }
        return GboardSettingsText.format(
                context,
                R.string.gboard_patches_gigaam_selector_summary_missing_named,
                shortName);
    }

    private static void configureNewPreference(
            Context context,
            Object gigaAmPref,
            Object ramblerPref,
            Object standardPref,
            Class<?> prefBaseClass) {
        setKey(gigaAmPref, ramblerPref, standardPref, prefBaseClass, PREF_KEY_DICTATION_TYPE_GIGAAM);
        setPersistentFalse(gigaAmPref, prefBaseClass);
        refreshTitleAndSummary(
                context, gigaAmPref, ramblerPref, standardPref, prefBaseClass, true);
        copyOrderAfter(gigaAmPref, ramblerPref, standardPref, prefBaseClass);
        copyDependency(gigaAmPref, ramblerPref, standardPref, prefBaseClass);
    }

    private static void refreshTitleAndSummary(
            Context context,
            Object gigaAmPref,
            Object ramblerPref,
            Object standardPref,
            Class<?> prefBaseClass,
            boolean allowProbe) {
        String title = GboardSettingsText.get(
                context, R.string.gboard_patches_gigaam_selector_title);
        String summary = formatSelectorSummary(
                context, GigaAmModelManager.getInstance().getState(context));
        setTitleAndSummary(
                gigaAmPref, ramblerPref, standardPref, prefBaseClass, title, summary, allowProbe);
    }

    private static void syncCheckedState(
            Context context,
            Object gigaAmPref,
            Object ramblerPref,
            Object standardPref,
            Class<?> prefBaseClass) {
        if (GigaAmSettings.isGigaAmSelected(context)) {
            setChecked(ramblerPref, false, ramblerPref, standardPref, prefBaseClass);
            if (standardPref != null) {
                setChecked(standardPref, false, ramblerPref, standardPref, prefBaseClass);
            }
            setChecked(gigaAmPref, true, ramblerPref, standardPref, prefBaseClass);
        } else {
            setChecked(gigaAmPref, false, ramblerPref, standardPref, prefBaseClass);
        }
    }

    private static void wireRadioClickListener(
            Context context,
            Object gigaAmPref,
            Object ramblerPref,
            Object standardPref,
            Class<?> prefBaseClass) {
        ListenerField match = findSelectorListenerField(gigaAmPref.getClass(), ramblerPref, prefBaseClass);
        if (match == null) {
            Log.w(TAG, "Could not locate SelectorWithWidgetPreference click listener interface");
            return;
        }
        final Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        final WeakReference<Object> gigaRef = new WeakReference<Object>(gigaAmPref);
        final WeakReference<Object> ramblerRef = new WeakReference<Object>(ramblerPref);
        final WeakReference<Object> standardRef = new WeakReference<Object>(standardPref);
        InvocationHandler handler = new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                String name = method.getName();
                if ("equals".equals(name) && args != null && args.length == 1) {
                    return Boolean.valueOf(proxy == args[0]);
                }
                if ("hashCode".equals(name) && (args == null || args.length == 0)) {
                    return Integer.valueOf(System.identityHashCode(proxy));
                }
                if ("toString".equals(name) && (args == null || args.length == 0)) {
                    return "GigaAmRadioClickListener";
                }
                try {
                    GigaAmSettings.setGigaAmSelected(appContext, true);
                    try {
                        GboardAdvancedVoiceSettings.writeEnabled(
                                GboardPatchesSettings.preferences(appContext), true);
                    } catch (Throwable ignored) {
                    }
                    GboardRamblerSettings.writeRamblerEnabled(appContext, false);
                    Object currentRambler = ramblerRef.get();
                    Object currentStandard = standardRef.get();
                    Object currentGiga = gigaRef.get();
                    if (currentRambler != null) {
                        setChecked(currentRambler, false, currentRambler, currentStandard, prefBaseClass);
                    }
                    if (currentStandard != null) {
                        setChecked(currentStandard, false, currentRambler, currentStandard, prefBaseClass);
                    }
                    if (currentGiga != null) {
                        setChecked(currentGiga, true, currentRambler, currentStandard, prefBaseClass);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Failed handling GigaAM radio selection click", t);
                }
                return null;
            }
        };
        ClassLoader loader = match.listenerType.getClassLoader();
        if (loader == null) {
            loader = gigaAmPref.getClass().getClassLoader();
        }
        Object proxy = Proxy.newProxyInstance(loader, new Class<?>[]{match.listenerType}, handler);
        if (match.setterMethod != null) {
            try {
                match.setterMethod.setAccessible(true);
                match.setterMethod.invoke(gigaAmPref, proxy);
                return;
            } catch (Throwable ignored) {
            }
        }
        try {
            match.field.setAccessible(true);
            match.field.set(gigaAmPref, proxy);
        } catch (Throwable t) {
            Log.w(TAG, "Failed assigning GigaAM radio click listener", t);
        }
    }

    private static void wireExtraWidgetListener(
            Context context,
            Object gigaAmPref,
            Class<?> prefBaseClass) {
        Method setter = findExtraWidgetListenerSetter(gigaAmPref.getClass(), prefBaseClass);
        if (setter == null) {
            Log.w(TAG, "Could not locate SelectorWithWidgetPreference extra widget click setter");
            return;
        }
        final Context fallbackContext = context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        View.OnClickListener listener = new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                Context target = (view != null && view.getContext() != null)
                        ? view.getContext()
                        : fallbackContext;
                openGigaAmSettings(target);
            }
        };
        try {
            setter.setAccessible(true);
            setter.invoke(gigaAmPref, listener);
        } catch (Throwable t) {
            Log.w(TAG, "Failed wiring GigaAM extra widget settings button", t);
        }
    }

    private static ListenerField findSelectorListenerField(
            Class<?> prefClass,
            Object ramblerPref,
            Class<?> prefBaseClass) {
        List<Class<?>> searchOrder = selectorSearchOrder(prefClass, prefBaseClass);
        // Prefer 1-arg listeners assignable from ramblerPref before falling back to 0-arg void.
        for (int pass = 0; pass < 2; pass++) {
            boolean requireSingleArg = (pass == 0);
            for (Class<?> owner : searchOrder) {
                for (Field field : owner.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    Class<?> fieldType = field.getType();
                    Method listenerMethod = singleAbstractVoidListenerMethod(
                            fieldType, ramblerPref, requireSingleArg);
                    if (listenerMethod == null) {
                        continue;
                    }
                    Method setter = findSingleArgVoidSetter(owner, prefClass, fieldType);
                    return new ListenerField(field, fieldType, setter);
                }
            }
        }
        return null;
    }

    private static Method findSingleArgVoidSetter(
            Class<?> owner,
            Class<?> prefClass,
            Class<?> paramType) {
        for (Class<?> current = prefClass; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                int mods = method.getModifiers();
                if (Modifier.isStatic(mods) || !Modifier.isPublic(mods)) {
                    continue;
                }
                if (method.getReturnType() != void.class) {
                    continue;
                }
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 1 && params[0] == paramType) {
                    return method;
                }
            }
            if (current == owner) {
                break;
            }
        }
        return null;
    }

    private static Method singleAbstractVoidListenerMethod(
            Class<?> candidateInterface,
            Object ramblerPref,
            boolean requireSingleArg) {
        if (!candidateInterface.isInterface() || candidateInterface.isPrimitive()) {
            return null;
        }
        String name = candidateInterface.getName();
        if (name.startsWith("java.")
                || "android.view.View$OnClickListener".equals(name)
                || "android.view.View$OnLongClickListener".equals(name)) {
            return null;
        }
        Method singleMethod = null;
        for (Method method : candidateInterface.getMethods()) {
            int mods = method.getModifiers();
            if (Modifier.isStatic(mods) || !Modifier.isAbstract(mods) || isObjectMethod(method)) {
                continue;
            }
            if (singleMethod != null) {
                return null;
            }
            singleMethod = method;
        }
        if (singleMethod == null || singleMethod.getReturnType() != void.class) {
            return null;
        }
        Class<?>[] params = singleMethod.getParameterTypes();
        if (params.length == 1 && params[0].isInstance(ramblerPref)) {
            return singleMethod;
        }
        if (!requireSingleArg && params.length == 0) {
            return singleMethod;
        }
        return null;
    }

    private static Method findExtraWidgetListenerSetter(Class<?> prefClass, Class<?> prefBaseClass) {
        Method cached = EXTRA_WIDGET_LISTENER_CACHE.get(prefClass);
        if (cached != null) {
            return cached;
        }
        List<Class<?>> searchOrder = selectorSearchOrder(prefClass, prefBaseClass);
        for (Class<?> owner : searchOrder) {
            List<Method> candidates = new ArrayList<Method>();
            for (Method method : owner.getDeclaredMethods()) {
                int mods = method.getModifiers();
                if (Modifier.isStatic(mods) || !Modifier.isPublic(mods)) {
                    continue;
                }
                if (method.getReturnType() != void.class) {
                    continue;
                }
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 1 && params[0] == View.OnClickListener.class) {
                    String lower = method.getName().toLowerCase(Locale.US);
                    if (lower.contains("extra") || lower.contains("widget")) {
                        EXTRA_WIDGET_LISTENER_CACHE.put(prefClass, method);
                        return method;
                    }
                    candidates.add(method);
                }
            }
            if (candidates.size() == 1) {
                Method winner = candidates.get(0);
                EXTRA_WIDGET_LISTENER_CACHE.put(prefClass, winner);
                return winner;
            }
        }
        return null;
    }

    /** Prefers superclass(es) (SelectorWithWidgetPreference) before CustomSelectorWithWidgetPreference. */
    private static List<Class<?>> selectorSearchOrder(Class<?> prefClass, Class<?> prefBaseClass) {
        List<Class<?>> order = new ArrayList<Class<?>>();
        for (Class<?> c = prefClass.getSuperclass(); c != null && c != Object.class && c != prefBaseClass; c = c.getSuperclass()) {
            order.add(c);
        }
        if (prefClass != prefBaseClass) {
            order.add(prefClass);
        }
        return order;
    }

    private static Object instantiatePreference(Context context, Object ramblerPref) {
        Class<?> prefClass = ramblerPref.getClass();
        try {
            Constructor<?> ctor = prefClass.getConstructor(Context.class, AttributeSet.class);
            return ctor.newInstance(context, null);
        } catch (Throwable ignored) {
        }
        try {
            Constructor<?> ctor = prefClass.getDeclaredConstructor(Context.class, AttributeSet.class);
            ctor.setAccessible(true);
            return ctor.newInstance(context, null);
        } catch (Throwable ignored) {
        }
        try {
            Constructor<?> ctor = prefClass.getConstructor(Context.class);
            return ctor.newInstance(context);
        } catch (Throwable ignored) {
        }
        try {
            Constructor<?> ctor = prefClass.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            return ctor.newInstance(context);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Context resolveContext(Object fragment, Object preference) {
        Context fromPref = extractContextFromObject(preference);
        if (fromPref != null) {
            return fromPref;
        }
        return extractContextFromObject(fragment);
    }

    private static Context extractContextFromObject(Object target) {
        if (target == null) {
            return null;
        }
        if (target instanceof Context) {
            return (Context) target;
        }
        String[] preferredMethods = {"getContext", "requireContext", "getActivity"};
        for (String methodName : preferredMethods) {
            Object value = invokeNoArgIfPresent(target, methodName);
            if (value instanceof Context) {
                return (Context) value;
            }
        }
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                if (!Context.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                Object value = readFieldQuietly(target, field);
                if (value instanceof Context) {
                    return (Context) value;
                }
            }
        }
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                int mods = method.getModifiers();
                if (Modifier.isStatic(mods) || !Modifier.isPublic(mods)) {
                    continue;
                }
                if (method.getParameterTypes().length == 0
                        && Context.class.isAssignableFrom(method.getReturnType())) {
                    try {
                        Object value = method.invoke(target);
                        if (value instanceof Context) {
                            return (Context) value;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return null;
    }

    private static Class<?> preferenceBaseClass(Class<?> prefClass) {
        Class<?> current = prefClass;
        while (current != null && current.getSuperclass() != null && current.getSuperclass() != Object.class) {
            current = current.getSuperclass();
        }
        return current == Object.class ? null : current;
    }

    private static Object findParentGroup(
            Object fragment,
            Object ramblerPref,
            Class<?> prefBaseClass) {
        Object directParent = invokeNoArgIfPresent(ramblerPref, "getParent");
        if (directParent != null && directParent != ramblerPref
                && groupContainsIdentity(directParent, ramblerPref, prefBaseClass)) {
            return directParent;
        }
        for (Class<?> c = ramblerPref.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
                    continue;
                }
                Object value = readFieldQuietly(ramblerPref, field);
                if (value != null && value != ramblerPref && prefBaseClass.isInstance(value)
                        && groupContainsIdentity(value, ramblerPref, prefBaseClass)) {
                    return value;
                }
            }
        }
        if (fragment != null) {
            Object screen = findPreferenceScreen(fragment, prefBaseClass);
            if (screen != null) {
                Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
                Object found = searchParentRecursively(screen, ramblerPref, prefBaseClass, visited);
                if (found != null) {
                    return found;
                }
            }
            Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
            return scanObjectForParentGroup(fragment, ramblerPref, prefBaseClass, visited, 0);
        }
        return null;
    }

    private static Object findPreferenceScreen(Object fragment, Class<?> prefBaseClass) {
        Object screen = invokeNoArgIfPresent(fragment, "getPreferenceScreen");
        if (screen != null && prefBaseClass.isInstance(screen)) {
            return screen;
        }
        Object manager = invokeNoArgIfPresent(fragment, "getPreferenceManager");
        if (manager != null) {
            Object fromManager = invokeNoArgIfPresent(manager, "getPreferenceScreen");
            if (fromManager != null && prefBaseClass.isInstance(fromManager)) {
                return fromManager;
            }
        }
        return null;
    }

    private static Object scanObjectForParentGroup(
            Object root,
            Object targetPref,
            Class<?> prefBaseClass,
            Set<Object> visited,
            int depth) {
        if (root == null || depth > 2 || !visited.add(root)) {
            return null;
        }
        for (Class<?> c = root.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            String className = c.getName();
            if (className.startsWith("java.") || className.startsWith("android.")) {
                continue;
            }
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
                    continue;
                }
                Class<?> type = field.getType();
                if (type == String.class || Context.class.isAssignableFrom(type)
                        || View.class.isAssignableFrom(type)) {
                    continue;
                }
                Object value = readFieldQuietly(root, field);
                if (value == null) {
                    continue;
                }
                if (prefBaseClass.isInstance(value)) {
                    Set<Object> prefVisited = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
                    Object found = searchParentRecursively(value, targetPref, prefBaseClass, prefVisited);
                    if (found != null) {
                        return found;
                    }
                } else if (depth < 2 && !type.isArray()) {
                    String valueClass = value.getClass().getName();
                    if (!valueClass.startsWith("java.") && !valueClass.startsWith("android.")) {
                        Object found = scanObjectForParentGroup(
                                value, targetPref, prefBaseClass, visited, depth + 1);
                        if (found != null) {
                            return found;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static Object searchParentRecursively(
            Object group,
            Object targetPref,
            Class<?> prefBaseClass,
            Set<Object> visited) {
        if (group == null || !visited.add(group)) {
            return null;
        }
        List<Object> children = getChildren(group, prefBaseClass);
        for (Object child : children) {
            if (child == targetPref) {
                return group;
            }
        }
        for (Object child : children) {
            if (child != null && prefBaseClass.isInstance(child)) {
                Object nested = searchParentRecursively(child, targetPref, prefBaseClass, visited);
                if (nested != null) {
                    return nested;
                }
            }
        }
        return null;
    }

    private static boolean groupContainsIdentity(
            Object group,
            Object targetPref,
            Class<?> prefBaseClass) {
        List<Object> children = getChildren(group, prefBaseClass);
        for (Object child : children) {
            if (child == targetPref) {
                return true;
            }
        }
        return false;
    }

    private static List<Object> getChildren(Object group, Class<?> prefBaseClass) {
        Object countObj = invokeNoArgIfPresent(group, "getPreferenceCount");
        Method getPref = findMethod(group.getClass(), "getPreference", int.class);
        if (countObj instanceof Integer && getPref != null) {
            int count = ((Integer) countObj).intValue();
            List<Object> result = new ArrayList<Object>(Math.max(0, count));
            try {
                getPref.setAccessible(true);
                for (int i = 0; i < count; i++) {
                    result.add(getPref.invoke(group, Integer.valueOf(i)));
                }
                return result;
            } catch (Throwable ignored) {
            }
        }
        for (Class<?> c = group.getClass(); c != null && c != Object.class && c != prefBaseClass; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())
                        || !List.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                Object listObj = readFieldQuietly(group, field);
                if (!(listObj instanceof List<?>)) {
                    continue;
                }
                List<?> list = (List<?>) listObj;
                if (list.isEmpty()) {
                    continue;
                }
                boolean looksLikePrefList = true;
                for (Object item : list) {
                    if (item != null && !prefBaseClass.isInstance(item)) {
                        looksLikePrefList = false;
                        break;
                    }
                }
                if (looksLikePrefList) {
                    return new ArrayList<Object>(list);
                }
            }
        }
        return Collections.emptyList();
    }

    private static Object findExistingGigaAmPref(Object parentGroup, Class<?> prefBaseClass) {
        Method findByCharSeq = findMethod(parentGroup.getClass(), "findPreference", CharSequence.class);
        if (findByCharSeq == null) {
            findByCharSeq = findMethod(parentGroup.getClass(), "findPreference", String.class);
        }
        if (findByCharSeq != null) {
            try {
                findByCharSeq.setAccessible(true);
                Object found = findByCharSeq.invoke(parentGroup, PREF_KEY_DICTATION_TYPE_GIGAAM);
                if (found != null) {
                    return found;
                }
            } catch (Throwable ignored) {
            }
        }
        for (Object child : getChildren(parentGroup, prefBaseClass)) {
            if (child == null) {
                continue;
            }
            Object key = invokeNoArgIfPresent(child, "getKey");
            if (PREF_KEY_DICTATION_TYPE_GIGAAM.equals(key)) {
                return child;
            }
            if (hasStringFieldEqualTo(child, prefBaseClass, PREF_KEY_DICTATION_TYPE_GIGAAM)) {
                return child;
            }
        }
        return null;
    }

    private static boolean hasStringFieldEqualTo(
            Object target,
            Class<?> prefBaseClass,
            String expected) {
        for (Field field : prefBaseClass.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.getType() != String.class) {
                continue;
            }
            Object value = readFieldQuietly(target, field);
            if (expected.equals(value)) {
                return true;
            }
        }
        return false;
    }

    private static void setKey(
            Object gigaAmPref,
            Object ramblerPref,
            Object standardPref,
            Class<?> prefBaseClass,
            String key) {
        Method setter = findMethod(prefBaseClass, "setKey", String.class);
        if (setter == null) {
            setter = findMethod(prefBaseClass, "setKey", CharSequence.class);
        }
        if (setter != null) {
            try {
                setter.setAccessible(true);
                setter.invoke(gigaAmPref, key);
                return;
            } catch (Throwable ignored) {
            }
        }
        Field keyField = discoverKeyField(ramblerPref, standardPref, prefBaseClass);
        if (keyField != null) {
            writeFieldQuietly(gigaAmPref, keyField, key);
        }
    }

    private static Field discoverKeyField(
            Object ramblerPref,
            Object standardPref,
            Class<?> prefBaseClass) {
        Field cached = KEY_FIELD_CACHE.get(prefBaseClass);
        if (cached != null) {
            return cached;
        }
        Object keyFromGetter = invokeNoArgIfPresent(ramblerPref, "getKey");
        if (keyFromGetter instanceof String) {
            for (Field field : prefBaseClass.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType() != String.class) {
                    continue;
                }
                if (keyFromGetter.equals(readFieldQuietly(ramblerPref, field))) {
                    KEY_FIELD_CACHE.put(prefBaseClass, field);
                    return field;
                }
            }
        }
        if (standardPref != null) {
            for (Field field : prefBaseClass.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType() != String.class) {
                    continue;
                }
                Object rVal = readFieldQuietly(ramblerPref, field);
                Object sVal = readFieldQuietly(standardPref, field);
                if (isKeyLikeString(rVal) && isKeyLikeString(sVal) && !rVal.equals(sVal)) {
                    KEY_FIELD_CACHE.put(prefBaseClass, field);
                    return field;
                }
            }
        }
        return null;
    }

    private static void setPersistentFalse(Object gigaAmPref, Class<?> prefBaseClass) {
        Method setter = findMethod(prefBaseClass, "setPersistent", boolean.class);
        if (setter != null) {
            try {
                setter.setAccessible(true);
                setter.invoke(gigaAmPref, Boolean.FALSE);
                return;
            } catch (Throwable ignored) {
            }
        }
        try {
            Field persistentField = prefBaseClass.getDeclaredField("mPersistent");
            if (!Modifier.isStatic(persistentField.getModifiers())
                    && persistentField.getType() == boolean.class) {
                persistentField.setAccessible(true);
                persistentField.setBoolean(gigaAmPref, false);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void setTitleAndSummary(
            Object gigaAmPref,
            Object ramblerPref,
            Object standardPref,
            Class<?> prefBaseClass,
            String title,
            String summary,
            boolean allowProbe) {
        Method setTitle = resolveTextSetter(
                SET_TITLE_CACHE,
                TITLE_FIELD_CACHE,
                "setTitle",
                "getTitle",
                true,
                gigaAmPref,
                ramblerPref,
                standardPref,
                prefBaseClass,
                allowProbe);
        Method setSummary = resolveTextSetter(
                SET_SUMMARY_CACHE,
                SUMMARY_FIELD_CACHE,
                "setSummary",
                "getSummary",
                false,
                gigaAmPref,
                ramblerPref,
                standardPref,
                prefBaseClass,
                allowProbe);

        if (setTitle != null) {
            invokeQuietly(setTitle, gigaAmPref, title);
        } else {
            Field titleField = discoverTextField(
                    TITLE_FIELD_CACHE, "getTitle", true, ramblerPref, standardPref, prefBaseClass);
            if (titleField != null) {
                writeFieldQuietly(gigaAmPref, titleField, title);
            }
        }

        if (setSummary != null) {
            invokeQuietly(setSummary, gigaAmPref, summary);
        } else {
            Field summaryField = discoverTextField(
                    SUMMARY_FIELD_CACHE, "getSummary", false, ramblerPref, standardPref, prefBaseClass);
            if (summaryField != null) {
                writeFieldQuietly(gigaAmPref, summaryField, summary);
            }
        }
    }

    private static Method resolveTextSetter(
            Map<Class<?>, Method> methodCache,
            Map<Class<?>, Field> fieldCache,
            String setterName,
            String getterName,
            boolean pickShorter,
            Object gigaAmPref,
            Object ramblerPref,
            Object standardPref,
            Class<?> prefBaseClass,
            boolean allowProbe) {
        Method cached = methodCache.get(prefBaseClass);
        if (cached != null) {
            return cached;
        }
        Method byName = findMethod(prefBaseClass, setterName, CharSequence.class);
        if (byName == null) {
            byName = findMethod(prefBaseClass, setterName, String.class);
        }
        if (byName != null) {
            methodCache.put(prefBaseClass, byName);
            return byName;
        }
        if (!allowProbe) {
            return null;
        }
        Field targetField = discoverTextField(
                fieldCache, getterName, pickShorter, ramblerPref, standardPref, prefBaseClass);
        if (targetField == null) {
            return null;
        }
        Object originalValue = readFieldQuietly(gigaAmPref, targetField);
        // Only probe methods while gigaAmPref is detached or safely restore immediately.
        String sentinel = "__gigaam_probe_" + (pickShorter ? "title__" : "summary__");
        for (Method method : prefBaseClass.getDeclaredMethods()) {
            int mods = method.getModifiers();
            if (Modifier.isStatic(mods) || !Modifier.isPublic(mods)) {
                continue;
            }
            if (method.getReturnType() != void.class) {
                continue;
            }
            Class<?>[] params = method.getParameterTypes();
            if (params.length != 1 || params[0] != CharSequence.class) {
                continue;
            }
            try {
                method.setAccessible(true);
                method.invoke(gigaAmPref, sentinel);
                Object updated = readFieldQuietly(gigaAmPref, targetField);
                if (sentinel.equals(updated)) {
                    writeFieldQuietly(gigaAmPref, targetField, originalValue);
                    methodCache.put(prefBaseClass, method);
                    return method;
                }
            } catch (Throwable ignored) {
            }
            writeFieldQuietly(gigaAmPref, targetField, originalValue);
        }
        return null;
    }

    private static Field discoverTextField(
            Map<Class<?>, Field> cache,
            String getterName,
            boolean pickShorter,
            Object ramblerPref,
            Object standardPref,
            Class<?> prefBaseClass) {
        Field cached = cache.get(prefBaseClass);
        if (cached != null) {
            return cached;
        }
        Object getterValue = invokeNoArgIfPresent(ramblerPref, getterName);
        if (getterValue instanceof CharSequence) {
            for (Field field : prefBaseClass.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())
                        || !CharSequence.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                if (getterValue.equals(readFieldQuietly(ramblerPref, field))) {
                    cache.put(prefBaseClass, field);
                    return field;
                }
            }
        }
        Field keyField = discoverKeyField(ramblerPref, standardPref, prefBaseClass);
        Field depField = discoverDependencyField(ramblerPref, standardPref, prefBaseClass);
        List<Field> textCandidates = new ArrayList<Field>();
        for (Field field : prefBaseClass.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())
                    || !CharSequence.class.isAssignableFrom(field.getType())) {
                continue;
            }
            if (field.equals(keyField) || field.equals(depField)) {
                continue;
            }
            Object rVal = readFieldQuietly(ramblerPref, field);
            if (!(rVal instanceof CharSequence)) {
                continue;
            }
            String text = rVal.toString();
            if (text.isEmpty() || KEY_LIKE_PATTERN.matcher(text).matches()) {
                continue;
            }
            textCandidates.add(field);
        }
        if (textCandidates.isEmpty()) {
            return null;
        }
        if (textCandidates.size() == 1) {
            if (!pickShorter) {
                return null;
            }
            Field only = textCandidates.get(0);
            cache.put(prefBaseClass, only);
            return only;
        }
        Field shortest = textCandidates.get(0);
        Field longest = textCandidates.get(0);
        int shortestLen = stringLength(readFieldQuietly(ramblerPref, shortest));
        int longestLen = shortestLen;
        for (int i = 1; i < textCandidates.size(); i++) {
            Field candidate = textCandidates.get(i);
            int len = stringLength(readFieldQuietly(ramblerPref, candidate));
            if (len < shortestLen) {
                shortestLen = len;
                shortest = candidate;
            }
            if (len > longestLen) {
                longestLen = len;
                longest = candidate;
            }
        }
        Field chosen = pickShorter ? shortest : (longest != shortest ? longest : null);
        if (chosen != null) {
            cache.put(prefBaseClass, chosen);
        }
        return chosen;
    }

    private static void copyOrderAfter(
            Object gigaAmPref,
            Object ramblerPref,
            Object standardPref,
            Class<?> prefBaseClass) {
        Object refPref = standardPref != null ? standardPref : ramblerPref;
        Object orderObj = invokeNoArgIfPresent(refPref, "getOrder");
        Method setOrder = findMethod(prefBaseClass, "setOrder", int.class);
        if (orderObj instanceof Integer && setOrder != null) {
            int refOrder = ((Integer) orderObj).intValue();
            int nextOrder = refOrder == Integer.MAX_VALUE ? Integer.MAX_VALUE : refOrder + 1;
            invokeQuietly(setOrder, gigaAmPref, Integer.valueOf(nextOrder));
            return;
        }
        Field orderField = ORDER_FIELD_CACHE.get(prefBaseClass);
        if (orderField == null) {
            for (Field field : prefBaseClass.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType() != int.class) {
                    continue;
                }
                Object freshVal = readFieldQuietly(gigaAmPref, field);
                if (Integer.valueOf(Integer.MAX_VALUE).equals(freshVal)) {
                    orderField = field;
                    ORDER_FIELD_CACHE.put(prefBaseClass, field);
                    break;
                }
            }
        }
        if (orderField != null) {
            Object refVal = readFieldQuietly(refPref, orderField);
            if (refVal instanceof Integer) {
                int refOrder = ((Integer) refVal).intValue();
                int nextOrder = refOrder == Integer.MAX_VALUE ? Integer.MAX_VALUE : refOrder + 1;
                writeFieldQuietly(gigaAmPref, orderField, Integer.valueOf(nextOrder));
            }
        }
    }

    private static void copyDependency(
            Object gigaAmPref,
            Object ramblerPref,
            Object standardPref,
            Class<?> prefBaseClass) {
        Object depObj = invokeNoArgIfPresent(ramblerPref, "getDependency");
        Method setDep = findMethod(prefBaseClass, "setDependency", String.class);
        if (depObj instanceof String && setDep != null) {
            invokeQuietly(setDep, gigaAmPref, depObj);
            return;
        }
        Field depField = discoverDependencyField(ramblerPref, standardPref, prefBaseClass);
        if (depField != null) {
            Object val = readFieldQuietly(ramblerPref, depField);
            if (val instanceof String && !((String) val).isEmpty()) {
                writeFieldQuietly(gigaAmPref, depField, val);
            }
        }
    }

    private static Field discoverDependencyField(
            Object ramblerPref,
            Object standardPref,
            Class<?> prefBaseClass) {
        Field cached = DEPENDENCY_FIELD_CACHE.get(prefBaseClass);
        if (cached != null) {
            return cached;
        }
        Object getterValue = invokeNoArgIfPresent(ramblerPref, "getDependency");
        if (getterValue instanceof String) {
            for (Field field : prefBaseClass.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType() != String.class) {
                    continue;
                }
                if (getterValue.equals(readFieldQuietly(ramblerPref, field))) {
                    DEPENDENCY_FIELD_CACHE.put(prefBaseClass, field);
                    return field;
                }
            }
        }
        if (standardPref != null) {
            for (Field field : prefBaseClass.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.getType() != String.class) {
                    continue;
                }
                Object rVal = readFieldQuietly(ramblerPref, field);
                Object sVal = readFieldQuietly(standardPref, field);
                if (isKeyLikeString(rVal) && rVal.equals(sVal)) {
                    DEPENDENCY_FIELD_CACHE.put(prefBaseClass, field);
                    return field;
                }
            }
        }
        return null;
    }

    private static boolean addPreference(
            Object parentGroup,
            Object gigaAmPref,
            Class<?> prefBaseClass) {
        Class<?> groupClass = parentGroup.getClass();
        Method cached = ADD_PREFERENCE_CACHE.get(groupClass);
        if (cached != null) {
            try {
                cached.setAccessible(true);
                cached.invoke(parentGroup, gigaAmPref);
                if (groupContainsIdentity(parentGroup, gigaAmPref, prefBaseClass)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        Method exact = findAssignableSingleArgMethod(
                groupClass, "addPreference", gigaAmPref.getClass(), null);
        if (exact != null
                && (exact.getReturnType() == boolean.class || exact.getReturnType() == void.class)) {
            try {
                exact.setAccessible(true);
                Object result = exact.invoke(parentGroup, gigaAmPref);
                if (Boolean.TRUE.equals(result)
                        || groupContainsIdentity(parentGroup, gigaAmPref, prefBaseClass)) {
                    ADD_PREFERENCE_CACHE.put(groupClass, exact);
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        // R8 may shrink PreferenceGroup.addPreference(Preference):boolean to void when callers
        // ignore the return value; probe boolean-returning methods first, then void-returning ones.
        Class<?>[] returnTypes = new Class<?>[]{boolean.class, void.class};
        for (Class<?> expectedReturn : returnTypes) {
            for (Class<?> c = groupClass; c != null && c != Object.class && c != prefBaseClass; c = c.getSuperclass()) {
                for (Method method : c.getDeclaredMethods()) {
                    int mods = method.getModifiers();
                    if (Modifier.isStatic(mods) || !Modifier.isPublic(mods)) {
                        continue;
                    }
                    if (method.getReturnType() != expectedReturn) {
                        continue;
                    }
                    Class<?>[] params = method.getParameterTypes();
                    if (params.length != 1 || !params[0].isAssignableFrom(gigaAmPref.getClass())) {
                        continue;
                    }
                    try {
                        method.setAccessible(true);
                        method.invoke(parentGroup, gigaAmPref);
                        if (groupContainsIdentity(parentGroup, gigaAmPref, prefBaseClass)) {
                            ADD_PREFERENCE_CACHE.put(groupClass, method);
                            return true;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return false;
    }

    private static void setChecked(
            Object pref,
            boolean checked,
            Object ramblerPref,
            Object standardPref,
            Class<?> prefBaseClass) {
        if (pref == null) {
            return;
        }
        Method setter = findSetCheckedMethod(pref, ramblerPref, standardPref, prefBaseClass);
        if (setter != null) {
            invokeQuietly(setter, pref, Boolean.valueOf(checked));
        }
    }

    private static Method findSetCheckedMethod(
            Object target,
            Object ramblerPref,
            Object standardPref,
            Class<?> prefBaseClass) {
        Class<?> targetClass = target.getClass();
        Method cached = SET_CHECKED_CACHE.get(targetClass);
        if (cached != null) {
            return cached;
        }
        Method byName = findMethod(targetClass, "setChecked", boolean.class);
        if (byName != null) {
            SET_CHECKED_CACHE.put(targetClass, byName);
            return byName;
        }

        // Order from TwoStatePreference (directly below Preference) down to targetClass.
        List<Class<?>> chainBottomUp = new ArrayList<Class<?>>();
        for (Class<?> c = targetClass; c != null && c != Object.class && c != prefBaseClass; c = c.getSuperclass()) {
            chainBottomUp.add(c);
        }
        Collections.reverse(chainBottomUp);
        List<Method> candidates = new ArrayList<Method>();
        for (Class<?> owner : chainBottomUp) {
            for (Method method : owner.getDeclaredMethods()) {
                int mods = method.getModifiers();
                if (Modifier.isStatic(mods) || !Modifier.isPublic(mods)) {
                    continue;
                }
                if (method.getReturnType() != void.class) {
                    continue;
                }
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 1 && params[0] == boolean.class) {
                    candidates.add(method);
                }
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        if (candidates.size() == 1) {
            Method only = candidates.get(0);
            SET_CHECKED_CACHE.put(targetClass, only);
            return only;
        }

        // Only probe when target is detached (not yet attached to a parent group).
        if (ramblerPref != null && target != ramblerPref && target != standardPref) {
            List<Field> boolFields = collectBooleanFields(targetClass, prefBaseClass);
            Map<Field, Boolean> snapshot = snapshotBooleans(target, boolFields);
            Field differingField = findSingleDifferingBooleanField(
                    boolFields, ramblerPref, standardPref);
            Method matchedByDiff = null;
            for (Method candidate : candidates) {
                try {
                    candidate.setAccessible(true);
                    candidate.invoke(target, Boolean.TRUE);
                    int changedCount = 0;
                    boolean changedDiffField = false;
                    for (Field field : boolFields) {
                        Boolean before = snapshot.get(field);
                        Object after = readFieldQuietly(target, field);
                        if (before != null && !before.equals(after)) {
                            changedCount++;
                            if (field.equals(differingField)) {
                                changedDiffField = true;
                            }
                        }
                    }
                    restoreBooleans(target, snapshot);
                    // TwoStatePreference.setChecked(true) mutates both mChecked and mCheckedSet.
                    if (changedCount >= 2) {
                        SET_CHECKED_CACHE.put(targetClass, candidate);
                        return candidate;
                    }
                    if (changedDiffField) {
                        matchedByDiff = candidate;
                    }
                } catch (Throwable ignored) {
                    restoreBooleans(target, snapshot);
                }
            }
            if (matchedByDiff != null) {
                SET_CHECKED_CACHE.put(targetClass, matchedByDiff);
                return matchedByDiff;
            }
        }
        return null;
    }

    private static List<Field> collectBooleanFields(Class<?> targetClass, Class<?> prefBaseClass) {
        List<Field> fields = new ArrayList<Field>();
        for (Class<?> c = targetClass; c != null && c != Object.class && c != prefBaseClass; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) && field.getType() == boolean.class) {
                    fields.add(field);
                }
            }
        }
        return fields;
    }

    private static Map<Field, Boolean> snapshotBooleans(Object target, List<Field> fields) {
        Map<Field, Boolean> snapshot = new IdentityHashMap<Field, Boolean>();
        for (Field field : fields) {
            Object value = readFieldQuietly(target, field);
            if (value instanceof Boolean) {
                snapshot.put(field, (Boolean) value);
            }
        }
        return snapshot;
    }

    private static void restoreBooleans(Object target, Map<Field, Boolean> snapshot) {
        for (Map.Entry<Field, Boolean> entry : snapshot.entrySet()) {
            writeFieldQuietly(target, entry.getKey(), entry.getValue());
        }
    }

    private static Field findSingleDifferingBooleanField(
            List<Field> fields,
            Object ramblerPref,
            Object standardPref) {
        if (ramblerPref == null || standardPref == null) {
            return null;
        }
        Field match = null;
        for (Field field : fields) {
            Object rVal = readFieldQuietly(ramblerPref, field);
            Object sVal = readFieldQuietly(standardPref, field);
            if (rVal instanceof Boolean && sVal instanceof Boolean && !rVal.equals(sVal)) {
                if (match != null) {
                    return null;
                }
                match = field;
            }
        }
        return match;
    }

    private static Method findMethod(Class<?> owner, String name, Class<?>... params) {
        for (Class<?> c = owner; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static Method findAssignableSingleArgMethod(
            Class<?> owner,
            String name,
            Class<?> argClass,
            Class<?> returnType) {
        for (Class<?> c = owner; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (!name.equals(method.getName()) || Modifier.isStatic(method.getModifiers())) {
                    continue;
                }
                if (returnType != null && method.getReturnType() != returnType) {
                    continue;
                }
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 1 && params[0].isAssignableFrom(argClass)) {
                    return method;
                }
            }
        }
        return null;
    }

    private static Object invokeNoArgIfPresent(Object target, String name) {
        if (target == null) {
            return null;
        }
        Method method = findMethod(target.getClass(), name);
        if (method == null || Modifier.isStatic(method.getModifiers())) {
            return null;
        }
        try {
            method.setAccessible(true);
            return method.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void invokeQuietly(Method method, Object target, Object arg) {
        try {
            method.setAccessible(true);
            method.invoke(target, arg);
        } catch (Throwable ignored) {
        }
    }

    private static Object readFieldQuietly(Object target, Field field) {
        try {
            field.setAccessible(true);
            return field.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeFieldQuietly(Object target, Field field, Object value) {
        try {
            field.setAccessible(true);
            field.set(target, value);
        } catch (Throwable ignored) {
        }
    }

    private static boolean isKeyLikeString(Object value) {
        if (!(value instanceof String)) {
            return false;
        }
        String str = (String) value;
        return !str.isEmpty() && KEY_LIKE_PATTERN.matcher(str).matches();
    }

    private static int stringLength(Object value) {
        return value instanceof CharSequence ? ((CharSequence) value).length() : Integer.MAX_VALUE;
    }

    private static boolean isObjectMethod(Method method) {
        String name = method.getName();
        Class<?>[] params = method.getParameterTypes();
        if ("equals".equals(name) && params.length == 1 && params[0] == Object.class) {
            return true;
        }
        if ("hashCode".equals(name) && params.length == 0) {
            return true;
        }
        return "toString".equals(name) && params.length == 0;
    }

    private static final class ListenerField {
        final Field field;
        final Class<?> listenerType;
        final Method setterMethod;

        ListenerField(Field field, Class<?> listenerType, Method setterMethod) {
            this.field = field;
            this.listenerType = listenerType;
            this.setterMethod = setterMethod;
        }
    }
}
