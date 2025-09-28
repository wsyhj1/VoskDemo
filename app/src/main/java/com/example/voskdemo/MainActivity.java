package com.example.voskdemo;

import android.Manifest;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.text.method.ScrollingMovementMethod;
import android.os.SystemClock;
import android.widget.Button;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.android.RecognitionListener;
import org.vosk.android.SpeechService;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import android.media.MediaMetadataRetriever;

public class MainActivity extends AppCompatActivity implements RecognitionListener {

    private static final String TAG = "VoskDemo";

    private Model model;
    private SpeechService speechService;
    private TextView tvResult;
    private TextView tvTranscript;
    private Button btnRealtime, btnFile, btnClear, btnStop;
    private long lastUiUpdateMs = 0L;
    private static final long MIN_UI_INTERVAL_MS = 400L;
    private String lastTranscriptText = "";
    private volatile boolean isRecognizing = false;

    private ActivityResultLauncher<String> filePickerLauncher;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvResult = findViewById(R.id.tvResult);
        tvTranscript = findViewById(R.id.tvTranscript);
        tvResult.setMovementMethod(ScrollingMovementMethod.getInstance());
        tvTranscript.setMovementMethod(ScrollingMovementMethod.getInstance());
        btnRealtime = findViewById(R.id.btnRealtime);
        btnFile = findViewById(R.id.btnFile);
        btnClear = findViewById(R.id.btnClear);
        btnStop = findViewById(R.id.btnStop);

        // 请求录音权限
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        }

        // 文件选择器
        filePickerLauncher = registerForActivityResult(
                new ActivityResultContracts.GetContent(),
                uri -> {
                    if (uri != null) {
                        recognizeFromUri(uri);
                    }
                }
        );

        // 模型加载线程
        new Thread(() -> {
            try {
                model = loadModelWithLogs();
                runOnUiThread(() -> {
                    btnRealtime.setOnClickListener(v -> startRealtimeRecognition());
                    btnFile.setOnClickListener(v -> filePickerLauncher.launch("audio/*"));
                    btnClear.setOnClickListener(v -> clearTranscript());
                    btnStop.setOnClickListener(v -> stopRecognition());
                });
            } catch (IOException e) {
                Log.e(TAG, "加载模型失败", e);
            }
        }).start();
    }

    /**
     * UI 文本节流更新：Partial 使用 400ms 节流；Final/Result 立即更新。
     */
    private void updateResultThrottled(String text, boolean force) {
        long now = SystemClock.uptimeMillis();
        if (!force && (now - lastUiUpdateMs) < MIN_UI_INTERVAL_MS) {
            return;
        }
        lastUiUpdateMs = now;
        runOnUiThread(() -> {
            tvResult.setText(text);
            tvResult.post(() -> {
                if (tvResult.getLayout() != null) {
                    int scrollY = tvResult.getLayout().getHeight() - tvResult.getHeight();
                    if (scrollY > 0) tvResult.scrollTo(0, scrollY);
                }
            });
        });
    }

    /** 递归拷贝 assets 文件夹到内部存储，并打印日志 */
    private void copyAssetFolderWithLogs(String assetFolder, File destFolder) throws IOException {
        String[] assets = getAssets().list(assetFolder);
        if (assets == null || assets.length == 0) {
            // 文件
            InputStream in = getAssets().open(assetFolder);
            File outFile = new File(destFolder, new File(assetFolder).getName());
            FileOutputStream out = new FileOutputStream(outFile);

            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            in.close();
            out.close();
            Log.d(TAG, "拷贝文件: " + outFile.getAbsolutePath());
        } else {
            // 文件夹
            File newFolder = new File(destFolder, new File(assetFolder).getName());
            if (!newFolder.exists()) newFolder.mkdirs();
            Log.d(TAG, "创建文件夹: " + newFolder.getAbsolutePath());

            for (String asset : assets) {
                copyAssetFolderWithLogs(assetFolder + "/" + asset, newFolder);
            }
        }
    }

    /**
     * 正确拷贝 assets 下的目录结构到指定目标路径，避免额外嵌套一层同名目录。
     * 例如：copyAssetPath("model", modelDir) 将把 assets/model 的内容直接拷贝到 modelDir 下。
     */
    private void copyAssetPath(String assetPath, File destPath) throws IOException {
        String[] children = getAssets().list(assetPath);
        if (children == null || children.length == 0) {
            // 文件
            if (destPath.getParentFile() != null && !destPath.getParentFile().exists()) {
                destPath.getParentFile().mkdirs();
            }
            InputStream in = getAssets().open(assetPath);
            FileOutputStream out = new FileOutputStream(destPath);
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            in.close();
            out.close();
            Log.d(TAG, "拷贝文件: " + destPath.getAbsolutePath());
        } else {
            // 目录
            if (!destPath.exists()) {
                destPath.mkdirs();
                Log.d(TAG, "创建文件夹: " + destPath.getAbsolutePath());
            }
            for (String child : children) {
                copyAssetPath(assetPath + "/" + child, new File(destPath, child));
            }
        }
    }

    /** 拷贝模型到内部存储并打印目录内容 */
    private Model loadModelWithLogs() throws IOException {
        File modelDir = new File(getFilesDir(), "model");
        if (!modelDir.exists()) {
            modelDir.mkdirs();
            Log.d(TAG, "创建内部存储模型文件夹: " + modelDir.getAbsolutePath());
            // 正确拷贝，避免生成 model/model 的多余嵌套
            copyAssetPath("model", modelDir);
        } else {
            Log.d(TAG, "模型文件夹已存在: " + modelDir.getAbsolutePath());
            if (!containsVoskModel(modelDir)) {
                Log.w(TAG, "检测到模型目录结构不完整，执行清理并重新拷贝");
                deleteRecursively(modelDir);
                modelDir.mkdirs();
                copyAssetPath("model", modelDir);
            }
        }

        // 打印内部存储模型文件夹内容
        printDirectoryContents(modelDir);

        return new Model(modelDir.getAbsolutePath());
    }

    /** 判断目录下是否包含 Vosk 模型的关键文件 */
    private boolean containsVoskModel(File root) {
        File amFinal = new File(root, "am/final.mdl");
        File graphFst = new File(root, "graph/HCLr.fst");
        File conf = new File(root, "conf/model.conf");
        return amFinal.exists() && graphFst.exists() && conf.exists();
    }

    /** 递归删除目录 */
    private void deleteRecursively(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        if (!file.delete()) {
            Log.w(TAG, "删除失败: " + file.getAbsolutePath());
        }
    }

    /** 打印文件夹内容，用于调试 */
    private void printDirectoryContents(File dir) {
        if (!dir.exists()) {
            Log.e(TAG, "目录不存在: " + dir.getAbsolutePath());
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            Log.e(TAG, "目录为空: " + dir.getAbsolutePath());
            return;
        }
        for (File f : files) {
            if (f.isDirectory()) {
                Log.d(TAG, "目录: " + f.getAbsolutePath());
                printDirectoryContents(f); // 递归打印
            } else {
                Log.d(TAG, "文件: " + f.getAbsolutePath());
            }
        }
    }

    /** 实时识别 */
    private void startRealtimeRecognition() {
        if (isRecognizing) {
            appendTranscriptLine("[识别已在进行中，请先停止当前识别]");
            return;
        }
        
        try {
            isRecognizing = true;
            Recognizer rec = new Recognizer(model, 16000.0f);
            speechService = new SpeechService(rec, 16000.0f);
            speechService.startListening(this);
            tvResult.setText("正在实时识别...");
            appendTranscriptLine("[开始实时识别]");
            lastTranscriptText = ""; // 重置去重标记
        } catch (Exception e) {
            Log.e(TAG, "实时识别启动失败", e);
            isRecognizing = false;
        }
    }

    /** 文件识别 - 改进版本 */
    private void recognizeFromUri(Uri uri) {
        if (isRecognizing) {
            appendTranscriptLine("[识别已在进行中，请先停止当前识别]");
            return;
        }
        
        appendTranscriptLine("[开始文件识别]");
        lastTranscriptText = ""; // 重置去重标记
        isRecognizing = true;
        
        new Thread(() -> {
            try {
                // 获取音频文件信息
                MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                retriever.setDataSource(this, uri);
                String duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                String sampleRate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE);
                retriever.release();
                
                appendTranscriptLine("[音频时长: " + (duration != null ? (Integer.parseInt(duration) / 1000) + "秒" : "未知") + "]");
                appendTranscriptLine("[采样率: " + (sampleRate != null ? sampleRate + "Hz" : "未知") + "]");
                
                // 直接读取音频文件，不进行复杂转换
                InputStream inputStream = getContentResolver().openInputStream(uri);
                Recognizer rec = new Recognizer(model, 16000.0f);
                
                // 使用更大的缓冲区，提高处理效率
                byte[] buffer = new byte[3200]; // 16kHz * 2字节 * 100ms = 3200字节
                int bytesRead;
                long totalBytes = 0;
                
                appendTranscriptLine("[开始处理音频数据...]");
                
                while ((bytesRead = inputStream.read(buffer)) >= 0 && isRecognizing) {
                    totalBytes += bytesRead;
                    
                    // 只处理完整的音频块
                    if (bytesRead == buffer.length) {
                        if (rec.acceptWaveForm(buffer, bytesRead)) {
                            final String result = rec.getResult();
                            updateResultThrottled("Result: " + result, true);
                            appendTranscriptLine(cleanJsonResult(result));
                        } else {
                            final String partial = rec.getPartialResult();
                            updateResultThrottled("Partial: " + partial, false);
                        }
                    } else {
                        // 处理最后一个不完整的块
                        byte[] lastChunk = new byte[bytesRead];
                        System.arraycopy(buffer, 0, lastChunk, 0, bytesRead);
                        if (rec.acceptWaveForm(lastChunk, bytesRead)) {
                            final String result = rec.getResult();
                            updateResultThrottled("Result: " + result, true);
                            appendTranscriptLine(cleanJsonResult(result));
                        }
                    }
                    
                    // 添加小延迟，让用户看到处理进度
                    Thread.sleep(20);
                }
                
                inputStream.close();
                
                if (isRecognizing) {
                    // 获取最终结果
                    final String finalResult = rec.getFinalResult();
                    updateResultThrottled("Final: " + finalResult, true);
                    appendTranscriptLine(cleanJsonResult(finalResult));
                    appendTranscriptLine("[文件识别完成，处理了 " + totalBytes + " 字节]");
                } else {
                    appendTranscriptLine("[文件识别已停止，处理了 " + totalBytes + " 字节]");
                }
                
            } catch (Exception e) {
                Log.e(TAG, "文件识别失败", e);
                appendTranscriptLine("[文件识别失败: " + e.getMessage() + "]");
            } finally {
                isRecognizing = false;
            }
        }).start();
    }

    // RecognitionListener 回调
    @Override
    public void onResult(String hypothesis) {
        if (!isRecognizing) return;
        updateResultThrottled("Result: " + hypothesis, true);
        appendTranscriptLine(cleanJsonResult(hypothesis));
    }

    @Override
    public void onPartialResult(String hypothesis) {
        if (!isRecognizing) return;
        updateResultThrottled("Partial: " + hypothesis, false);
    }

    @Override
    public void onFinalResult(String hypothesis) {
        if (!isRecognizing) return;
        updateResultThrottled("Final: " + hypothesis, true);
        appendTranscriptLine(cleanJsonResult(hypothesis));
    }

    @Override
    public void onError(Exception e) {
        Log.e(TAG, "识别错误", e);
        isRecognizing = false;
        appendTranscriptLine("[识别错误: " + e.getMessage() + "]");
    }

    @Override
    public void onTimeout() {
        updateResultThrottled("超时", true);
        isRecognizing = false;
        appendTranscriptLine("[识别超时]");
    }

    /** 将识别结果追加到对话记录视图 */
    private void appendTranscriptLine(String text) {
        if (text == null || text.trim().isEmpty()) return;
        
        // 去重：避免重复添加相同内容
        if (text.equals(lastTranscriptText)) return;
        lastTranscriptText = text;
        
        runOnUiThread(() -> {
            if (tvTranscript == null) return;
            
            // 添加时间戳
            String timestamp = java.text.DateFormat.getTimeInstance().format(new java.util.Date());
            String lineWithTime = "[" + timestamp + "] " + text;
            
            CharSequence old = tvTranscript.getText();
            StringBuilder sb = new StringBuilder();
            if (old != null) sb.append(old);
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
            sb.append(lineWithTime);
            
            tvTranscript.setText(sb.toString());
            tvTranscript.post(() -> {
                if (tvTranscript.getLayout() != null) {
                    int scrollY = tvTranscript.getLayout().getHeight() - tvTranscript.getHeight();
                    if (scrollY > 0) tvTranscript.scrollTo(0, scrollY);
                }
            });
        });
    }

    /**
     * Vosk 的 rec.get(Result|FinalResult) 返回 JSON 字符串，这里简单提取文本字段。
     * 若解析失败，则原样返回。
     */
    private String cleanJsonResult(String json) {
        if (json == null) return "";
        try {
            int idx = json.indexOf("\"text\":");
            if (idx >= 0) {
                int start = json.indexOf('"', idx + 7);
                int end = json.indexOf('"', start + 1);
                if (start >= 0 && end > start) {
                    return json.substring(start + 1, end);
                }
            }
        } catch (Exception ignored) { }
        return json;
    }

    /** 清空对话记录 */
    private void clearTranscript() {
        runOnUiThread(() -> {
            if (tvTranscript != null) {
                tvTranscript.setText("对话记录：\n");
                lastTranscriptText = "";
            }
        });
    }

    /** 停止识别 */
    private void stopRecognition() {
        if (!isRecognizing) {
            appendTranscriptLine("[当前没有进行中的识别]");
            return;
        }
        
        isRecognizing = false;
        
        // 停止实时识别
        if (speechService != null) {
            speechService.stop();
            speechService = null;
        }
        
        runOnUiThread(() -> {
            tvResult.setText("识别已停止");
            appendTranscriptLine("[识别已停止]");
        });
    }

}
