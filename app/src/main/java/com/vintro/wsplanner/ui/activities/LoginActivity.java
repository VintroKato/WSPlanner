package com.vintro.wsplanner.ui.activities;

import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.method.HideReturnsTransformationMethod;
import android.text.method.PasswordTransformationMethod;
import android.transition.ChangeBounds;
import android.transition.Transition;
import android.transition.TransitionManager;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.vintro.wsplanner.R;
import com.vintro.wsplanner.data.ScheduleRepository;
import com.vintro.wsplanner.data.preferences.PreferencesManager;
import com.vintro.wsplanner.enums.AppTheme;
import com.vintro.wsplanner.enums.InputState;
import com.vintro.wsplanner.enums.Language;
import com.vintro.wsplanner.network.MoodleAutologinManager;
import com.vintro.wsplanner.network.PUW;
import com.vintro.wsplanner.network.StudyPlanScraper;
import com.vintro.wsplanner.services.CourseSetupService;
import com.vintro.wsplanner.services.ScheduleSyncWorker;
import com.vintro.wsplanner.ui.helpers.AnimationHelper;
import com.vintro.wsplanner.ui.helpers.UIHelper;
import com.vintro.wsplanner.utils.AppExecutors;
import com.vintro.wsplanner.utils.Logger;
import com.vintro.wsplanner.utils.NetworkUtils;

import java.util.concurrent.atomic.AtomicInteger;

public class LoginActivity extends AppCompatActivity {
    public static final String EXTRA_FROM_STUDENT_PANEL = "extra_from_student_panel";
    public static final String EXTRA_PREFILL_CREDENTIALS = "extra_prefill_credentials";

    ViewGroup layout;
    EditText loginInput;
    EditText passwordInput;
    ProgressBar progressBar;
    TextView errorLabel;
    Button confirmButton;
    ImageButton backButton;
    ImageButton buttonSettings;
    ImageButton buttonTogglePassword;
    Handler handler = new Handler(Looper.getMainLooper());

    private InputState loginInputState = InputState.NORMAL;
    private InputState passwordInputState = InputState.NORMAL;
    private Language currentLanguage;
    private AppTheme currentTheme;
    private boolean isPasswordVisible = false;
    private boolean isUpdatingPasswordVisibility = false;
    private boolean isFromStudentPanel = false;
    private final AtomicInteger loginCheckGeneration = new AtomicInteger(0);

    @Override
    public void onCreate(Bundle icicle) {
        super.onCreate(icicle);
        Logger.d("LoginActivity.onCreate", "LoginActivity created");
        UIHelper.setSelectedTheme(this);
        UIHelper.setSelectedLanguage(this);
        EdgeToEdge.enable(this);
        UIHelper.setupSystemBars(this);
        setContentView(R.layout.activity_login);

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main), (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, Math.max(systemBars.bottom, ime.bottom));
            return insets;
        });

        UIHelper.bindOnboardingSteps(this, 1);

        isFromStudentPanel = getIntent().getBooleanExtra(EXTRA_FROM_STUDENT_PANEL, false);

        layout = findViewById(R.id.content_container);
        loginInput = findViewById(R.id.login_input);
        passwordInput = findViewById(R.id.password_input);
        progressBar = findViewById(R.id.progress_bar);
        errorLabel = findViewById(R.id.error_label);
        confirmButton = findViewById(R.id.confirm_button);
        backButton = findViewById(R.id.back_button);
        buttonSettings = findViewById(R.id.button_settings);
        buttonTogglePassword = findViewById(R.id.button_toggle_password);

        currentLanguage = PreferencesManager.getLanguagePref(this);
        currentTheme = PreferencesManager.getThemePref(this);

        if (backButton != null) {
            if (isFromStudentPanel) {
                backButton.setVisibility(View.VISIBLE);
                backButton.setOnClickListener(v -> finish());
            } else {
                backButton.setVisibility(View.GONE);
            }
        }

        if (buttonSettings != null) {
            buttonSettings.setOnClickListener(v -> {
                Logger.d("LoginActivity", "Opening SettingsActivity from LoginActivity");
                Intent intent = new Intent(this, SettingsActivity.class);
                intent.putExtra(SettingsActivity.EXTRA_HIDE_WIDGET_SETTINGS, true);
                startActivity(intent);
            });
        }

        if (icicle != null) {
            isPasswordVisible = icicle.getBoolean("is_password_visible", false);
        }
        applyPasswordVisibility();

        if (buttonTogglePassword != null) {
            buttonTogglePassword.bringToFront();
            buttonTogglePassword.setOnClickListener(v -> togglePasswordVisibility());
        }

        confirmButton.setEnabled(false);
        confirmButton.setAlpha(0.5f);

        confirmButton.setOnClickListener(this::handleBtnClick);

        loginInput.addTextChangedListener(onChangeHandler(loginInput, this::updateLoginState));
        passwordInput.addTextChangedListener(onChangeHandler(passwordInput, this::updatePasswordState));

        loginInput.setOnFocusChangeListener((v, hasFocus) -> updateInputBackgrounds());
        passwordInput.setOnFocusChangeListener((v, hasFocus) -> updateInputBackgrounds());

        boolean shouldPrefillCredentials = isFromStudentPanel
                || getIntent().getBooleanExtra(EXTRA_PREFILL_CREDENTIALS, false);
        if (shouldPrefillCredentials && icicle == null) {
            String savedLogin = PreferencesManager.getGlobalLoginPref(this);
            String savedPassword = PreferencesManager.getGlobalPasswordPref(this);
            if (savedLogin != null) {
                loginInput.setText(savedLogin);
                loginInput.setSelection(savedLogin.length());
            }
            if (savedPassword != null) {
                passwordInput.setText(savedPassword);
                passwordInput.setSelection(savedPassword.length());
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        Language lang = PreferencesManager.getLanguagePref(this);
        AppTheme theme = PreferencesManager.getThemePref(this);
        if (lang != currentLanguage || theme != currentTheme) {
            Logger.i("LoginActivity.onResume", "Language or theme changed (" + currentLanguage + "->" + lang + ", " + currentTheme + "->" + theme + "), recreating activity");
            recreate();
        }
    }

    @Override
    protected void onPause() {
        if (isPasswordVisible) {
            isPasswordVisible = false;
            applyPasswordVisibility();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        loginCheckGeneration.incrementAndGet();
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void updateLoginState() {
        setLoginState(InputState.NORMAL);
    }

    private void updatePasswordState() {
        setPasswordState(InputState.NORMAL);
    }

    private void updateInputBackgrounds() {
        AnimationHelper.animateInputState(this, loginInput, loginInputState, loginInputState);
        AnimationHelper.animateInputState(this, passwordInput, passwordInputState, passwordInputState);
    }

    private void handleBtnClick(View v) {
        String login = loginInput.getText().toString();
        String password = passwordInput.getText().toString();

        Logger.i("LoginActivity.handleBtnClick", "Saving global login credentials for user: " + Logger.maskSensitiveData(login) + ", advancing to SetupCourseActivity");
        PUW.clearSession();
        StudyPlanScraper.clearUrlCache(this);
        ScheduleSyncWorker.cancelPeriodicSync(this);
        CourseSetupService.getInstance().clearCache();
        ScheduleRepository.getInstance(this).invalidateCache();
        PreferencesManager.clearVisibleWeekdaysPref(this);
        PreferencesManager.deleteGlobalPrefs(this);
        boolean saved = PreferencesManager.saveGlobalPrefs(this, login, password, null, null, null, 1, null, null);
        if (!saved) {
            Logger.e("LoginActivity.handleBtnClick", "Failed to save encrypted credentials; prompting user to reset secure storage");
            new androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(R.string.keystore_error_title)
                    .setMessage(R.string.keystore_error_message)
                    .setCancelable(false)
                    .setPositiveButton(R.string.keystore_error_reset, (dialog, which) ->
                            PreferencesManager.resetCorruptedStorage(this))
                    .setNegativeButton(R.string.keystore_error_exit, (dialog, which) -> finishAffinity())
                    .show();
            return;
        }
        PreferencesManager.setOnboardingStage(this, PreferencesManager.ONBOARDING_STAGE_COURSE);
        MoodleAutologinManager.prefetchAuthTokensAsync(getApplicationContext());

        Intent intent = new Intent(this, SetupCourseActivity.class);
        if (isFromStudentPanel) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        }
        startActivity(intent);
        finish();
    }

    private TextWatcher onChangeHandler(EditText input, Runnable stateUpdater) {
        return new TextWatcher() {
            private String lastText = input.getText() != null ? input.getText().toString() : "";

            @Override
            public void afterTextChanged(Editable editable) {
                String currentText = editable != null ? editable.toString() : "";
                if (isUpdatingPasswordVisibility || currentText.equals(lastText)) {
                    return;
                }
                lastText = currentText;

                loginCheckGeneration.incrementAndGet();
                setConfirmButtonEnabled(false);
                handler.removeCallbacksAndMessages(null);
                resetFields();
                stateUpdater.run();

                if (!currentText.isBlank()) {
                    handler.postDelayed(LoginActivity.this::checkData, 800);
                }
            }

            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}
        };
    }

    private void checkData() {
        setConfirmButtonEnabled(false);

        String login = loginInput.getText().toString();
        String password = passwordInput.getText().toString();

        if (login.isBlank() || password.isBlank()) {
            return;
        }

        if (!NetworkUtils.isNetworkAvailable(this)) {
            Logger.w("LoginActivity.checkData", "Login check aborted: device is offline");
            setCheckingNetworkError();
            return;
        }

        Logger.d("LoginActivity.checkData", "Verifying credentials for user: " + Logger.maskSensitiveData(login));

        resetFields();

        progressBar.setVisibility(View.VISIBLE);
        errorLabel.setVisibility(View.VISIBLE);
        errorLabel.setText(R.string.configure_status_checking);
        errorLabel.setTextColor(UIHelper.getThemeColor(this, R.attr.text_secondary));

        final int requestToken = loginCheckGeneration.incrementAndGet();
        AppExecutors.runIo(() -> {
            int result = PUW.checkLogin(login, password);
            Logger.d("LoginActivity.checkData", "Checking data in worker, result: " + result);

            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || requestToken != loginCheckGeneration.get()) {
                    Logger.d("LoginActivity.checkData", "Discarding stale login check response");
                    return;
                }
                Logger.d("LoginActivity.checkData", "Checking data in UI thread, result: " + result);

                if (result == -1) {
                    setCheckingNetworkError();
                } else if (result == 0) {
                    setCheckingError();
                } else if (result == 1) {
                    setCheckingOk();
                }
            });
        });
    }

    private void setCheckingNetworkError() {
        Logger.w("LoginActivity.setCheckingNetworkError", "Network error occurred during credentials check");
        progressBar.setVisibility(View.GONE);
        errorLabel.setVisibility(View.VISIBLE);
        errorLabel.setText(R.string.no_internet_connection);
        errorLabel.setTextColor(UIHelper.getThemeColor(this, R.attr.input_border_error));
        setLoginState(InputState.ERROR);
        setPasswordState(InputState.ERROR);
    }

    private void setCheckingOk() {
        Logger.i("LoginActivity.setCheckingOk", "Credentials valid, confirm button enabled");
        setConfirmButtonEnabled(true);
        setLoginState(InputState.OK);
        setPasswordState(InputState.OK);
        progressBar.setVisibility(View.GONE);
        errorLabel.setText(R.string.configure_status_ok);
        errorLabel.setTextColor(UIHelper.getThemeColor(this, R.attr.input_border_ok));

        hideKeyboard();
    }

    private void hideKeyboard() {
        View currentFocus = getCurrentFocus();
        if (currentFocus != null) {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(currentFocus.getWindowToken(), 0);
            }
            confirmButton.requestFocus();
            currentFocus.clearFocus();
        }
    }

    private void setCheckingError() {
        Logger.w("LoginActivity.setCheckingError", "Credentials check failed or invalid");
        progressBar.setVisibility(View.GONE);
        errorLabel.setText(R.string.configure_status_error);
        errorLabel.setTextColor(UIHelper.getThemeColor(this, R.attr.input_border_error));
        setLoginState(InputState.ERROR);
        setPasswordState(InputState.ERROR);
    }

    private void resetFields() {
        Transition transition = new ChangeBounds();
        transition.excludeTarget(errorLabel, true);
        transition.excludeTarget(progressBar, true);
        if (buttonTogglePassword != null) {
            transition.excludeTarget(buttonTogglePassword, true);
        }
        transition.setDuration(200);
        TransitionManager.beginDelayedTransition(layout, transition);

        progressBar.setVisibility(View.GONE);
        errorLabel.setVisibility(View.GONE);

        setLoginState(InputState.NORMAL);
        setPasswordState(InputState.NORMAL);
    }

    private void togglePasswordVisibility() {
        isPasswordVisible = !isPasswordVisible;
        Logger.d("LoginActivity.togglePasswordVisibility", "Password visibility toggled (visible=" + isPasswordVisible + ")");
        applyPasswordVisibility();
    }

    private void applyPasswordVisibility() {
        if (passwordInput == null || buttonTogglePassword == null) {
            return;
        }

        int selectionStart = passwordInput.getSelectionStart();
        int selectionEnd = passwordInput.getSelectionEnd();
        Typeface typeface = passwordInput.getTypeface();

        isUpdatingPasswordVisibility = true;
        try {
            if (isPasswordVisible) {
                passwordInput.setTransformationMethod(HideReturnsTransformationMethod.getInstance());
                buttonTogglePassword.setImageResource(R.drawable.ic_visibility);
                buttonTogglePassword.setContentDescription(getString(R.string.hide_password));
            } else {
                passwordInput.setTransformationMethod(PasswordTransformationMethod.getInstance());
                buttonTogglePassword.setImageResource(R.drawable.ic_visibility_off);
                buttonTogglePassword.setContentDescription(getString(R.string.show_password));
            }

            int iconColor = UIHelper.getThemeColor(this, R.attr.text_secondary);
            buttonTogglePassword.setColorFilter(iconColor);

            if (typeface != null) {
                passwordInput.setTypeface(typeface);
            }

            Editable text = passwordInput.getText();
            if (text != null) {
                if (selectionStart >= 0 && selectionEnd >= 0) {
                    passwordInput.setSelection(Math.min(selectionStart, text.length()), Math.min(selectionEnd, text.length()));
                } else {
                    passwordInput.setSelection(text.length());
                }
            }
        } finally {
            isUpdatingPasswordVisibility = false;
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean("is_password_visible", isPasswordVisible);
    }

    private void setLoginState(InputState state) {
        AnimationHelper.animateInputState(this, loginInput, state, loginInputState);
        loginInputState = state;
    }

    private void setPasswordState(InputState state) {
        AnimationHelper.animateInputState(this, passwordInput, state, passwordInputState);
        passwordInputState = state;
    }

    private void setConfirmButtonEnabled(boolean enabled) {
        confirmButton.setEnabled(enabled);
        AnimationHelper.animateAlpha(confirmButton, enabled ? 1f : 0.5f);
    }
}
