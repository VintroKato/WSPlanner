package com.vintro.wsplanner.ui.helpers;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.os.LocaleListCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.google.android.material.card.MaterialCardView;
import com.vintro.wsplanner.R;
import com.vintro.wsplanner.data.preferences.PreferencesManager;
import com.vintro.wsplanner.enums.AppTheme;
import com.vintro.wsplanner.enums.Language;
import com.vintro.wsplanner.utils.Logger;

import java.util.Locale;

public class UIHelper {
    public static boolean isNightTheme(Context context, AppTheme theme) {
        if (theme == AppTheme.DARK) {
            return true;
        } else if (theme == AppTheme.LIGHT) {
            return false;
        } else {
            int systemNight = Resources.getSystem().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
            if (systemNight == Configuration.UI_MODE_NIGHT_UNDEFINED && context != null) {
                systemNight = context.getApplicationContext().getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
            }
            return systemNight == Configuration.UI_MODE_NIGHT_YES;
        }
    }

    public static boolean isNightMode(Context context) {
        if (context == null) return false;
        AppTheme theme = PreferencesManager.getThemePref(context);
        return isNightTheme(context, theme);
    }

    public static void setupSystemBars(Activity activity) {
        if (activity == null) return;
        setupSystemBars(activity, isNightMode(activity));
    }

    public static void setupSystemBars(Activity activity, boolean isNight) {
        if (activity == null || activity.getWindow() == null) return;
        WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(activity.getWindow(), activity.getWindow().getDecorView());
        if (controller != null) {
            boolean isLight = !isNight;
            controller.setAppearanceLightStatusBars(isLight);
            controller.setAppearanceLightNavigationBars(isLight);
        }
    }

    // configure a translucent trampoline window with fully transparent edge-to-edge system bars
    public static void setupTransparentTrampolineWindow(Activity activity) {
        if (activity == null || activity.getWindow() == null) return;
        Window window = activity.getWindow();
        WindowCompat.setDecorFitsSystemWindows(window, false);
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setStatusBarContrastEnforced(false);
            window.setNavigationBarContrastEnforced(false);
        }
    }

    public static int getThemeColor(Context context, int colorAttr) {
        TypedValue typedValue = new TypedValue();
        context.getTheme().resolveAttribute(colorAttr, typedValue, true);
        return typedValue.data;
    }

    public static int getThemeColor(Resources.Theme theme, int colorAttr) {
        TypedValue typedValue = new TypedValue();
        theme.resolveAttribute(colorAttr, typedValue, true);
        return typedValue.data;
    }

    public static Context getThemedContext(Context context, boolean isNight) {
        Configuration config = new Configuration(context.getResources().getConfiguration());
        int nightMask = isNight ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO;
        config.uiMode = nightMask | (config.uiMode & ~Configuration.UI_MODE_NIGHT_MASK);
        Context themedContext = context.createConfigurationContext(config);
        themedContext.setTheme(R.style.Base_Theme_WSPlanner);
        return themedContext;
    }

    public static void setSelectedTheme(Context context) {
        AppTheme theme = PreferencesManager.getThemePref(context);
        Logger.d("UIHelper.setSelectedTheme", "Changing theme to " + theme);
        AppCompatDelegate.setDefaultNightMode(theme.value);
        if (context instanceof Activity) {
            setupSystemBars((Activity) context, isNightTheme(context, theme));
        }
    }

    // update activity configuration and rebase theme in place so new fragments resolve updated colors
    public static void applyNightModeWithoutRecreate(Activity activity, boolean isNight) {
        if (activity == null) return;
        Resources res = activity.getResources();
        Configuration config = new Configuration(res.getConfiguration());
        int desiredNightMask = isNight ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO;
        if ((config.uiMode & Configuration.UI_MODE_NIGHT_MASK) != desiredNightMask) {
            config.uiMode = desiredNightMask | (config.uiMode & ~Configuration.UI_MODE_NIGHT_MASK);
            res.updateConfiguration(config, res.getDisplayMetrics());
        }
        activity.getTheme().rebase();
        if (activity.getWindow() != null) {
            int appBg = getThemeColor(activity, R.attr.app_bg);
            activity.getWindow().setBackgroundDrawable(new ColorDrawable(appBg));
        }
        setupSystemBars(activity, isNight);
        Logger.d("UIHelper.applyNightModeWithoutRecreate", "Rebased activity theme without recreate (isNight=" + isNight + ")");
    }

    public static void setSelectedLanguage(Context context) {
        if (context == null) return;
        if (!PreferencesManager.hasExplicitLanguage(context)) {
            return;
        }
        Language language = PreferencesManager.getLanguagePref(context);
        Locale locale = new Locale(language.code);
        Locale.setDefault(locale);

        LocaleListCompat targetLocales = LocaleListCompat.forLanguageTags(language.code);
        LocaleListCompat currentLocales = AppCompatDelegate.getApplicationLocales();
        if (!targetLocales.toLanguageTags().equalsIgnoreCase(currentLocales.toLanguageTags())) {
            Logger.d("UIHelper.setSelectedLanguage", "Changing language to " + language + " with locales " + targetLocales.toLanguageTags());
            AppCompatDelegate.setApplicationLocales(targetLocales);
        }

        // keep legacy resource configuration sync only below Android 13 where LocaleManager is unavailable
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) {
            applyLocaleToResources(context, locale);
            Context appContext = context.getApplicationContext();
            if (appContext != null && appContext != context) {
                applyLocaleToResources(appContext, locale);
            }
        }
    }

    private static void applyLocaleToResources(Context context, Locale locale) {
        if (context == null) return;
        Resources res = context.getResources();
        if (res == null) return;
        Configuration currentConfig = res.getConfiguration();
        Locale currentLocale = currentConfig.getLocales().isEmpty() ? null : currentConfig.getLocales().get(0);
        if (currentLocale != null && locale.getLanguage().equalsIgnoreCase(currentLocale.getLanguage())) {
            return;
        }
        Configuration config = new Configuration(currentConfig);
        android.os.LocaleList localeList = new android.os.LocaleList(locale);
        android.os.LocaleList.setDefault(localeList);
        config.setLocales(localeList);
        res.updateConfiguration(config, res.getDisplayMetrics());
    }

    // apply checked state and unified stroke thickness on selectable cards
    public static void setSelectableCardChecked(Context context, MaterialCardView card, boolean checked) {
        if (context == null || card == null) return;
        card.setChecked(checked);
        float density = context.getResources().getDisplayMetrics().density;
        int strokePx = Math.max(1, Math.round((checked ? 1.5f : 1.0f) * density));
        card.setStrokeWidth(strokePx);
        card.setStrokeColor(getThemeColor(context, checked ? R.attr.card_checked_border : R.attr.card_border));
        card.setCardBackgroundColor(getThemeColor(context, checked ? R.attr.card_checked_bg : R.attr.card_bg));
    }

    // highlight completed and active steps in the four-step onboarding progress bar
    public static void bindOnboardingSteps(Activity activity, int currentStep) {
        if (activity == null) return;
        int activeColor = getThemeColor(activity, androidx.appcompat.R.attr.colorPrimary);
        int inactiveColor = getThemeColor(activity, R.attr.divider_color);
        int[] stepIds = new int[]{
                R.id.onboarding_step_1,
                R.id.onboarding_step_2,
                R.id.onboarding_step_3,
                R.id.onboarding_step_4
        };
        for (int i = 0; i < stepIds.length; i++) {
            View stepView = activity.findViewById(stepIds[i]);
            if (stepView != null) {
                int tint = (i + 1) <= currentStep ? activeColor : inactiveColor;
                stepView.setBackgroundTintList(ColorStateList.valueOf(tint));
            }
        }
    }
}
