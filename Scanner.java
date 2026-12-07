package org.vlauncher.phone;

import android.app.Activity;

import com.google.android.gms.tasks.OnCanceledListener;
import com.google.android.gms.tasks.OnFailureListener;
import com.google.android.gms.tasks.OnSuccessListener;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanner;
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning;

/**
 * Сканер QR-кодов от Google Play services: свой экран с камерой, разрешение на камеру приложению не нужно.
 * Python запускает start(), потом опрашивает isDone() и забирает getResult() / getError().
 */
public class Scanner {
    private static volatile String result = null;
    private static volatile String error = null;
    private static volatile boolean done = true;

    public static void start(final Activity activity) {
        result = null;
        error = null;
        done = false;
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    GmsBarcodeScannerOptions options = new GmsBarcodeScannerOptions.Builder()
                            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                            .build();
                    GmsBarcodeScanner scanner = GmsBarcodeScanning.getClient(activity, options);
                    scanner.startScan()
                            .addOnSuccessListener(new OnSuccessListener<Barcode>() {
                                @Override
                                public void onSuccess(Barcode barcode) {
                                    result = barcode.getRawValue();
                                    done = true;
                                }
                            })
                            .addOnCanceledListener(new OnCanceledListener() {
                                @Override
                                public void onCanceled() {
                                    error = "cancel";
                                    done = true;
                                }
                            })
                            .addOnFailureListener(new OnFailureListener() {
                                @Override
                                public void onFailure(Exception e) {
                                    error = String.valueOf(e.getMessage());
                                    done = true;
                                }
                            });
                } catch (Throwable t) {
                    error = String.valueOf(t.getMessage());
                    done = true;
                }
            }
        });
    }

    public static boolean isDone() {
        return done;
    }

    public static String getResult() {
        return result;
    }

    public static String getError() {
        return error;
    }
}
