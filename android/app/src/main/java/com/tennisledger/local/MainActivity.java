package com.tennisledger.local;

import android.os.Bundle;

import androidx.activity.OnBackPressedCallback;
import androidx.core.splashscreen.SplashScreen;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        SplashScreen.installSplashScreen(this);
        registerPlugin(TennisLedgerPlugin.class);
        super.onCreate(savedInstanceState);
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (getBridge() == null) {
                    moveTaskToBack(true);
                    return;
                }

                getBridge().getWebView().evaluateJavascript(
                    "document.dispatchEvent(new Event('tennisledger-native-back', {cancelable: true}))",
                    shouldBackground -> {
                        if (!"false".equals(shouldBackground)) {
                            moveTaskToBack(true);
                        }
                    }
                );
            }
        });
    }
}
