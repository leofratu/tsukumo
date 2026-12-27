package app.tsukumo.live;

import android.os.Bundle;

public final class MainActivityLifecycleBridge {
    private MainActivityLifecycleBridge() {}

    public static void onCreate(MainActivity activity, Bundle savedInstanceState) {
        activity.onCreate(savedInstanceState);
    }

    public static void onResume(MainActivity activity) {
        activity.onResume();
    }

    public static void onPause(MainActivity activity) {
        activity.onPause();
    }

    public static void onDestroy(MainActivity activity) {
        activity.onDestroy();
    }
}
