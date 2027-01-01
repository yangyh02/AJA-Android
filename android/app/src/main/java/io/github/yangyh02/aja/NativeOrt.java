package io.github.yangyh02.aja;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** Small synchronous CPU bridge. The Python task runner calls this off the UI thread. */
public final class NativeOrt {
    private static final int OCR_CLASSES = 6625;
    private static final Map<String, OrtSession> SESSIONS = new HashMap<>();

    private NativeOrt() {}

    private static OrtSession session(String path) throws OrtException {
        OrtSession model = SESSIONS.get(path);
        if (model == null) {
            try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
                options.setIntraOpNumThreads(2);
                options.setInterOpNumThreads(1);
                options.setMemoryPatternOptimization(false);
                options.setCPUArenaAllocator(false);
                model = OrtEnvironment.getEnvironment().createSession(path, options);
            }
            SESSIONS.put(path, model);
        }
        return model;
    }

    public static synchronized byte[] run(String path, byte[] input,
            int n, int c, int h, int w, boolean text) throws OrtException {
        String name = new File(path).getName();
        boolean valid = text
                ? name.equals("ch_PP-OCRv3_rec_infer.onnx") && n <= 6
                    && c == 3 && h == 48 && w >= 1 && w <= 1024
                : (name.equals("warehouse_rim.onnx") && n == 1 && c == 6 && h == 80 && w == 18)
                    || (name.equals("hero_encoder.onnx") && c == 3 && w == h
                        && ((h == 96 && n <= 16) || (h == 192 && n <= 5)));
        if (!valid || n <= 0 || input.length != 4 * n * c * h * w) {
            throw new IllegalArgumentException("模型输入尺寸错误");
        }
        OrtSession model = session(path);
        String key = model.getInputNames().iterator().next();
        ByteBuffer pixels = ByteBuffer.allocateDirect(input.length).order(ByteOrder.LITTLE_ENDIAN);
        pixels.put(input);
        pixels.rewind();
        try (OnnxTensor tensor = OnnxTensor.createTensor(OrtEnvironment.getEnvironment(),
                    pixels.asFloatBuffer(), new long[]{n, c, h, w});
             OrtSession.Result results = model.run(Collections.singletonMap(key, tensor))) {
            OnnxTensor out = (OnnxTensor) results.get(0);
            FloatBuffer values = out.getFloatBuffer();
            if (text) {
                long[] shape = out.getInfo().getShape();
                if (shape.length != 3 || shape[0] != n || shape[2] != OCR_CLASSES) {
                    throw new IllegalArgumentException("文字识别输出格式错误");
                }
                return bestCharacters(values);
            }
            ByteBuffer data = ByteBuffer.allocate(values.remaining() * 4).order(ByteOrder.LITTLE_ENDIAN);
            data.asFloatBuffer().put(values);
            return data.array();
        }
    }

    // Keep only the winning class and score for each CTC step, avoiding a
    // second copy of the entire 6,625-column output across the Python bridge.
    static byte[] bestCharacters(FloatBuffer values) {
        ByteBuffer labels = ByteBuffer.allocate(values.remaining() / OCR_CLASSES * 8)
                .order(ByteOrder.LITTLE_ENDIAN);
        while (values.hasRemaining()) {
            int index = 0;
            float best = values.get();
            for (int j = 1; j < OCR_CLASSES; ++j) {
                float value = values.get();
                if (value > best) {
                    index = j;
                    best = value;
                }
            }
            labels.putFloat(index);
            labels.putFloat(best);
        }
        return labels.array();
    }

    public static synchronized void release() {
        for (OrtSession session : SESSIONS.values()) {
            try {
                session.close();
            } catch (OrtException ignored) {
                // Attempt to close the remaining sessions during teardown.
            }
        }
        SESSIONS.clear();
    }
}
