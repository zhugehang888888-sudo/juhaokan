package com.oriontv.plus;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 崩溃日志：把未捕获异常的堆栈写到应用外部目录，下次启动展示，方便反馈问题。
 */
public final class CrashLog {

    private static final String NAME = "crash_last.txt";

    private CrashLog() {
    }

    public static void install(final Context ctx) {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    StringWriter sw = new StringWriter();
                    PrintWriter pw = new PrintWriter(sw);
                    sw.write("时间: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()) + "\n");
                    sw.write("设备: " + Build.MANUFACTURER + " " + Build.MODEL
                            + " / Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")\n");
                    sw.write("版本: " + version(ctx) + "\n");
                    sw.write("线程: " + t.getName() + "\n\n");
                    e.printStackTrace(pw);
                    pw.flush();
                    FileOutputStream fos = new FileOutputStream(file(ctx));
                    fos.write(sw.toString().getBytes("UTF-8"));
                    fos.close();
                } catch (Throwable ignored) {
                }
                if (prev != null) {
                    prev.uncaughtException(t, e);
                }
            }
        });
    }

    public static File file(Context ctx) {
        File d = ctx.getExternalFilesDir(null);
        if (d == null) {
            d = ctx.getFilesDir();
        }
        return new File(d, NAME);
    }

    public static String read(Context ctx) {
        try {
            File f = file(ctx);
            if (!f.exists()) {
                return null;
            }
            byte[] b = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n <= 0) {
                    break;
                }
                off += n;
            }
            in.close();
            return new String(b, 0, off, "UTF-8");
        } catch (Throwable e) {
            return null;
        }
    }

    public static void clear(Context ctx) {
        try {
            file(ctx).delete();
        } catch (Throwable ignored) {
        }
    }

    private static String version(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionName + " (" + pi.versionCode + ")";
        } catch (Throwable e) {
            return "-";
        }
    }
}
