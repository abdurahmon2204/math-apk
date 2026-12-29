package uz.matematik;

import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.FileProvider;
import androidx.exifinterface.media.ExifInterface;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public class MainActivity extends ComponentActivity {
    private WebView wv;
    private Uri photoUri;
    private ActivityResultLauncher<Uri> cam;
    private ActivityResultLauncher<String> pick;
    private volatile String lastImageB64 = null;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        cam = registerForActivityResult(new ActivityResultContracts.TakePicture(), ok -> { if (ok) onPicked(photoUri); });
        pick = registerForActivityResult(new ActivityResultContracts.GetContent(), u -> { if (u != null) onPicked(u); });
        wv = new WebView(this);
        setContentView(wv);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        wv.addJavascriptInterface(new Bridge(), "Android");
        wv.setWebViewClient(new WebViewClient());
        wv.loadUrl("file:///android_asset/index.html");
    }

    private SharedPreferences prefs() { return getSharedPreferences("cfg", MODE_PRIVATE); }

    class Bridge {
        @JavascriptInterface
        public void camera() {
            runOnUiThread(() -> {
                try {
                    File d = new File(getCacheDir(), "images");
                    d.mkdirs();
                    File f = File.createTempFile("p", ".jpg", d);
                    photoUri = FileProvider.getUriForFile(MainActivity.this, getPackageName() + ".fp", f);
                    cam.launch(photoUri);
                } catch (Exception e) { js("onOcrError()"); }
            });
        }

        @JavascriptInterface
        public void gallery() { runOnUiThread(() -> pick.launch("image/*")); }

        @JavascriptInterface
        public void clearImage() { lastImageB64 = null; }

        @JavascriptInterface
        public void setImage(final String b64) {
            lastImageB64 = b64;
            new Thread(() -> ocr(b64)).start();
        }

        @JavascriptInterface
        public void share(final String text) {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_TEXT, text);
                startActivity(Intent.createChooser(i, "Ulashish"));
            });
        }

        @JavascriptInterface
        public String getCfg(String p) {
            try {
                SharedPreferences sp = prefs();
                String active = sp.getString("provider", "gemini");
                String prov = (p == null || p.isEmpty()) ? active : p;
                JSONObject o = new JSONObject();
                o.put("provider", prov);
                o.put("active", active);
                o.put("key", sp.getString("key_" + prov, ""));
                o.put("model", sp.getString("model_" + prov, defModel(prov)));
                return o.toString();
            } catch (Exception e) { return "{}"; }
        }

        @JavascriptInterface
        public void saveCfg(String prov, String key, String model) {
            String m = (model == null || model.trim().isEmpty()) ? defModel(prov) : model.trim();
            prefs().edit()
                .putString("provider", prov)
                .putString("key_" + prov, key == null ? "" : key.trim())
                .putString("model_" + prov, m)
                .apply();
        }

        @JavascriptInterface
        public void ask(String system, String text, boolean withImage, String id) {
            final SharedPreferences sp = prefs();
            final String prov = sp.getString("provider", "gemini");
            final String key = sp.getString("key_" + prov, "");
            final String model = sp.getString("model_" + prov, defModel(prov));
            final String img = withImage ? lastImageB64 : null;
            new Thread(() -> {
                try {
                    String out = "claude".equals(prov)
                        ? callClaude(key, model, system, text, img)
                        : callGemini(key, model, system, text, img);
                    js("onAI(" + q(id) + ",true," + q(out) + ")");
                } catch (Exception e) {
                    String m = (e instanceof IOException ? "Internet yoki ulanish xatosi: " : "") + e.getMessage();
                    js("onAI(" + q(id) + ",false," + q(m) + ")");
                }
            }).start();
        }
    }

    private static String defModel(String p) { return "claude".equals(p) ? "claude-sonnet-5-6" : "gemini-3.8-flash"; }

    private static String q(String s) { return JSONObject.quote(s); }

    private static String post(String url, String[] hdr, JSONObject body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(20000);
        c.setReadTimeout(120000);
        c.setDoOutput(true);
        c.setRequestProperty("content-type", "application/json");
        for (int i = 0; i + 1 < hdr.length; i += 2) c.setRequestProperty(hdr[i], hdr[i + 1]);
        OutputStream os = c.getOutputStream();
        os.write(body.toString().getBytes("UTF-8"));
        os.close();
        int code = c.getResponseCode();
        String resp = readAll(code < 400 ? c.getInputStream() : c.getErrorStream());
        if (code >= 400) throw new Exception("HTTP " + code + ": " + errMsg(resp));
        return resp;
    }

    private static String callClaude(String key, String model, String system, String text, String img) throws Exception {
        JSONArray content = new JSONArray();
        if (img != null) {
            JSONObject src = new JSONObject();
            src.put("type", "base64");
            src.put("media_type", "image/jpeg");
            src.put("data", img);
            JSONObject ib = new JSONObject();
            ib.put("type", "image");
            ib.put("source", src);
            content.put(ib);
        }
        JSONObject tb = new JSONObject();
        tb.put("type", "text");
        tb.put("text", text);
        content.put(tb);
        JSONObject msg = new JSONObject();
        msg.put("role", "user");
        msg.put("content", content);
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("max_tokens", 8192);
        body.put("system", system);
        body.put("messages", new JSONArray().put(msg));
        String resp = post("https://api.anthropic.com/v1/messages",
            new String[]{"x-api-key", key, "anthropic-version", "2023-06-01"}, body);
        JSONArray ct = new JSONObject(resp).getJSONArray("content");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ct.length(); i++) {
            JSONObject o = ct.getJSONObject(i);
            if ("text".equals(o.optString("type"))) sb.append(o.optString("text"));
        }
        return sb.toString();
    }

    private static String callGemini(String key, String model, String system, String text, String img) throws Exception {
        JSONArray parts = new JSONArray();
        if (img != null) {
            JSONObject inl = new JSONObject();
            inl.put("mimeType", "image/jpeg");
            inl.put("data", img);
            JSONObject ip = new JSONObject();
            ip.put("inlineData", inl);
            parts.put(ip);
        }
        JSONObject tp = new JSONObject();
        tp.put("text", text);
        parts.put(tp);
        JSONObject user = new JSONObject();
        user.put("role", "user");
        user.put("parts", parts);
        JSONObject sp = new JSONObject();
        sp.put("text", system);
        JSONObject sys = new JSONObject();
        sys.put("parts", new JSONArray().put(sp));
        JSONObject gc = new JSONObject();
        gc.put("maxOutputTokens", 8192);
        gc.put("responseMimeType", "application/json");
        JSONObject body = new JSONObject();
        body.put("systemInstruction", sys);
        body.put("contents", new JSONArray().put(user));
        body.put("generationConfig", gc);
        String resp = post("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent",
            new String[]{"x-goog-api-key", key}, body);
        JSONArray cands = new JSONObject(resp).optJSONArray("candidates");
        if (cands == null || cands.length() == 0) throw new Exception("AI javob bermadi (so'rov bloklangan bo'lishi mumkin)");
        JSONObject cand = cands.getJSONObject(0);
        JSONObject cont = cand.optJSONObject("content");
        if (cont == null) throw new Exception("AI javobi bo'sh (" + cand.optString("finishReason") + ")");
        JSONArray ps = cont.getJSONArray("parts");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ps.length(); i++) {
            JSONObject o = ps.getJSONObject(i);
            if (!o.optBoolean("thought", false)) sb.append(o.optString("text"));
        }
        return sb.toString();
    }

    private void onPicked(Uri u) { loadImage(u); }

    private void loadImage(final Uri u) {
        new Thread(() -> {
            try {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                InputStream is = getContentResolver().openInputStream(u);
                BitmapFactory.decodeStream(is, null, o);
                is.close();
                int s = 1;
                while (Math.max(o.outWidth, o.outHeight) / s > 2400) s *= 2;
                BitmapFactory.Options o2 = new BitmapFactory.Options();
                o2.inSampleSize = s;
                is = getContentResolver().openInputStream(u);
                Bitmap bm = BitmapFactory.decodeStream(is, null, o2);
                is.close();
                int rot = 0;
                try {
                    is = getContentResolver().openInputStream(u);
                    int ori = new ExifInterface(is).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1);
                    is.close();
                    rot = ori == 6 ? 90 : ori == 3 ? 180 : ori == 8 ? 270 : 0;
                } catch (Exception ignored) { }
                if (rot != 0) {
                    Matrix m = new Matrix();
                    m.postRotate(rot);
                    bm = Bitmap.createBitmap(bm, 0, 0, bm.getWidth(), bm.getHeight(), m, true);
                }
                bm = fit(bm, 1568);
                js("onImage('data:image/jpeg;base64," + b64(bm, 85) + "')");
            } catch (Exception e) {
                js("onOcrError()");
            }
        }).start();
    }

    private static Bitmap fit(Bitmap b, int max) {
        float k = (float) max / Math.max(b.getWidth(), b.getHeight());
        if (k >= 1f) return b;
        return Bitmap.createScaledBitmap(b, Math.round(b.getWidth() * k), Math.round(b.getHeight() * k), true);
    }

    private static String b64(Bitmap b, int q) {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, q, bo);
        return Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
    }

    private static String readAll(InputStream is) throws IOException {
        if (is == null) return "";
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toString("UTF-8");
    }

    private static String errMsg(String resp) {
        try { return new JSONObject(resp).getJSONObject("error").getString("message"); }
        catch (Exception e) { return resp.length() > 200 ? resp.substring(0, 200) : resp; }
    }

    private void ocr(String b64) {
        try {
            byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
            Bitmap bm = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            InputImage im = InputImage.fromBitmap(bm, 0);
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).process(im)
                .addOnSuccessListener(t -> js("onOcr(" + q(t.getText()) + ")"))
                .addOnFailureListener(e -> js("onOcrError()"));
        } catch (Exception e) { js("onOcrError()"); }
    }

    private void js(final String c) { runOnUiThread(() -> wv.evaluateJavascript(c, null)); }
}
