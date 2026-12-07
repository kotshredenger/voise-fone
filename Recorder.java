package org.vlauncher.phone;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.io.FileOutputStream;

/** Пишет звук с микрофона в файл как сырой PCM 16 бит, 16 кГц, моно: ровно то, что ждёт распознаватель на ПК. */
public class Recorder {
    private static final int RATE = 16000;

    private AudioRecord rec;
    private Thread thread;
    private volatile boolean running = false;
    private volatile long bytes = 0;
    private volatile int peak = 0;

    public synchronized boolean start(final String path) {
        if (running) {
            return false;
        }
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) {
            return false;
        }
        try {
            rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 4096) * 2);
        } catch (Exception e) {
            rec = null;
            return false;
        }
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
            rec.release();
            rec = null;
            return false;
        }
        bytes = 0;
        peak = 0;
        running = true;
        try {
            rec.startRecording();
        } catch (Exception e) {
            running = false;
            rec.release();
            rec = null;
            return false;
        }
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] buf = new byte[4096];
                FileOutputStream out = null;
                try {
                    out = new FileOutputStream(path);
                    while (running) {
                        int n = rec.read(buf, 0, buf.length);
                        if (n < 0) {
                            break;
                        }
                        if (n > 0) {
                            out.write(buf, 0, n);
                            bytes += n;
                            for (int i = 0; i + 1 < n; i += 2) {
                                int v = (short) ((buf[i] & 0xff) | (buf[i + 1] << 8));
                                if (v < 0) {
                                    v = -v;
                                }
                                if (v > peak) {
                                    peak = v;
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    // запись оборвалась: вернём то, что успело записаться
                } finally {
                    try {
                        if (out != null) {
                            out.close();
                        }
                    } catch (Exception e) {
                        // ничего
                    }
                }
            }
        });
        thread.start();
        return true;
    }

    /** Останавливает запись и возвращает, сколько байт записано. */
    public synchronized long stop() {
        running = false;
        try {
            if (thread != null) {
                thread.join(1500);
            }
        } catch (InterruptedException e) {
            // ничего
        }
        thread = null;
        if (rec != null) {
            try {
                rec.stop();
            } catch (Exception e) {
                // ничего
            }
            rec.release();
            rec = null;
        }
        return bytes;
    }

    /** Самая громкая точка записи (0..32767): по ней видно, что микрофон вообще что-то слышал. */
    public int getPeak() {
        return peak;
    }
}
