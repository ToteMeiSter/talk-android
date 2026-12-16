/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH and Nextcloud contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.test.shadows;

import android.util.Log;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowLog;

/**
 * Adds the {@link Log#println(int, String, String)} implementation that {@link ShadowLog} 4.18.1 lacks.
 *
 * <p>OkHttp 5.5.1 selects its android platform in unit tests and bridges java.util.logging to
 * android.util.Log (AndroidLogHandler). The bridge is armed JVM-wide: the app-classloader path
 * uses the test shim android/util/Log.kt (println added there), while Robolectric-loaded okhttp
 * keeps running long after its Robolectric test and logs through the sandbox shadow. Without a
 * println implementation every FINE record kills the OkHttp thread with NoSuchMethodError
 * ("Exception in thread \"OkHttp TaskRunner/Dispatcher\""). Delegates to
 * {@link ShadowLog#println_native(int, int, String, String)} so the record is kept in the usual
 * shadow log store.</p>
 */
@Implements(Log.class)
public class ShadowLogPrintln extends ShadowLog {

    @Implementation
    protected static int println(int priority, String tag, String msg) {
        return println_native(0, priority, tag, msg);
    }
}
