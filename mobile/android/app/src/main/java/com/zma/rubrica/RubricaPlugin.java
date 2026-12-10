package com.zma.rubrica;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.print.PageRange;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintDocumentInfo;
import android.print.PrintManager;
import android.provider.OpenableColumns;
import android.security.KeyChain;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Base64;

import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.FileProvider;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanner;
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.KeyStore;
import java.security.cert.CertPath;
import java.security.cert.CertPathValidator;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXCertPathValidatorResult;
import java.security.cert.PKIXParameters;
import java.security.cert.X509Certificate;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Funciones nativas de Rúbrica para Android:
 * abrir / guardar con el selector de Android (incluye Drive y OneDrive), compartir, imprimir,
 * archivos recibidos desde otras apps, escáner de documentos y OCR de ML Kit (sin conexión) y
 * firma con los certificados instalados en Android.
 */
@CapacitorPlugin(name = "Rubrica")
public class RubricaPlugin extends Plugin {

    private ActivityResultLauncher<IntentSenderRequest> scanLauncher;
    private PluginCall pendingScan;
    private final List<JSObject> launchFiles = new ArrayList<>();
    private TextRecognizer recognizer;

    @Override
    public void load() {
        scanLauncher = getActivity().registerForActivityResult(
                new ActivityResultContracts.StartIntentSenderForResult(), this::onScanResult);
        // temporales de sesiones anteriores (archivos abiertos o compartidos que quedaron sin borrar)
        // (antes de recoger el archivo de «Abrir con», para no borrarlo; son pocos archivos)
        purgeDir(stageDir(), 0);
        purgeDir(new File(getContext().getCacheDir(), "compartir"), 60 * 60 * 1000L);
        purgeDir(saveDir(), 24 * 60 * 60 * 1000L);
        collectIntent(getActivity().getIntent(), false);
    }

    @Override
    protected void handleOnNewIntent(Intent intent) {
        super.handleOnNewIntent(intent);
        collectIntent(intent, true);
    }

    // ---------- Archivos recibidos («Abrir con», «Compartir») ----------

    private void collectIntent(Intent intent, boolean notify) {
        if (intent == null) return;
        List<Uri> uris = new ArrayList<>();
        String action = intent.getAction();
        if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null) {
            uris.add(intent.getData());
        } else if (Intent.ACTION_SEND.equals(action)) {
            Uri u = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) uris.addAll(list);
        }
        if (uris.isEmpty()) return;
        intent.setAction(Intent.ACTION_MAIN); // evita reabrir al recrear la actividad
        new Thread(() -> {
            JSArray arr = new JSArray();
            for (Uri u : uris) {
                try {
                    JSObject f = stageFile(u);
                    synchronized (launchFiles) { if (!notify) launchFiles.add(f); }
                    arr.put(f);
                } catch (Exception e) {
                    android.util.Log.e("Rubrica", "No se pudo leer " + u, e);
                }
            }
            if (notify) {
                JSObject ev = new JSObject();
                ev.put("files", arr);
                notifyListeners("filesReceived", ev, true);
            }
        }).start();
    }

    /* ---------- Contraseñas de la configuración (p. ej. servidor de marca de tiempo) ----------
       Se cifran con una clave AES-256-GCM que vive en el Android Keystore y nunca sale de él:
       el valor guardado en la configuración de la página no sirve fuera de este teléfono. */
    private static final String SECRET_ALIAS = "rubrica_secrets_v1";

    private SecretKey secretKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(SECRET_ALIAS)) return ((KeyStore.SecretKeyEntry) ks.getEntry(SECRET_ALIAS, null)).getSecretKey();
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(SECRET_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build());
        return kg.generateKey();
    }

    @PluginMethod
    public void secretProtect(PluginCall call) {
        String text = call.getString("text");
        if (text == null) { call.reject("Faltan datos"); return; }
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, secretKey());
            byte[] iv = c.getIV(), ct = c.doFinal(text.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, out, 0, iv.length); System.arraycopy(ct, 0, out, iv.length, ct.length);
            JSObject r = new JSObject(); r.put("v", Base64.encodeToString(out, Base64.NO_WRAP)); call.resolve(r);
        } catch (Exception e) { call.reject("No se pudo proteger la contraseña: " + e.getMessage()); }
    }

    @PluginMethod
    public void secretUnprotect(PluginCall call) {
        String v = call.getString("v");
        if (v == null) { call.reject("Faltan datos"); return; }
        try {
            byte[] in = Base64.decode(v, Base64.NO_WRAP);
            if (in.length < 13) throw new IllegalArgumentException("corto");
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, secretKey(), new GCMParameterSpec(128, in, 0, 12));
            JSObject r = new JSObject(); r.put("text", new String(c.doFinal(in, 12, in.length - 12), StandardCharsets.UTF_8)); call.resolve(r);
        } catch (Exception e) { call.reject("La contraseña guardada no se puede leer en este teléfono. Escríbala de nuevo en Preferencias de firma."); }
    }

    @PluginMethod
    public void getLaunchFiles(PluginCall call) {
        JSArray arr = new JSArray();
        synchronized (launchFiles) {
            for (JSObject f : launchFiles) arr.put(f);
            launchFiles.clear();
        }
        JSObject r = new JSObject();
        r.put("files", arr);
        call.resolve(r);
    }

    // ---------- Abrir / leer / escribir ----------

    @PluginMethod
    public void openDocument(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        String[] mimes = call.getBoolean("imagesOnly", false)
                ? new String[]{"image/*"}
                : new String[]{"application/pdf", "image/*"};
        i.putExtra(Intent.EXTRA_MIME_TYPES, mimes);
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, call.getBoolean("multiple", true));
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(call, i, "onOpenResult");
    }

    @ActivityCallback
    private void onOpenResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) {
            JSObject r = new JSObject();
            r.put("files", new JSArray());
            call.resolve(r);
            return;
        }
        Intent data = result.getData();
        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) for (int k = 0; k < clip.getItemCount(); k++) uris.add(clip.getItemAt(k).getUri());
        else if (data.getData() != null) uris.add(data.getData());
        new Thread(() -> {
            try {
                JSArray arr = new JSArray();
                for (Uri u : uris) {
                    persist(u);
                    arr.put(call.getBoolean("staged", false) ? stageFile(u) : fileInfo(u, true));
                }
                JSObject r = new JSObject();
                r.put("files", arr);
                call.resolve(r);
            } catch (Exception e) {
                call.reject("No se pudo abrir el archivo: " + e.getMessage(), e);
            }
        }).start();
    }

    @PluginMethod
    public void read(PluginCall call) {
        String uri = call.getString("uri");
        if (uri == null) { call.reject("Falta uri"); return; }
        try {
            Uri u = Uri.parse(uri);
            if (call.getBoolean("staged", false)) {
                new Thread(() -> {
                    try { call.resolve(stageFile(u)); }
                    catch (Exception e) { call.reject("No se pudo leer el archivo (puede haberse movido o borrado): " + e.getMessage(), e); }
                }).start();
            } else call.resolve(fileInfo(u, true));
        } catch (Exception e) {
            call.reject("No se pudo leer el archivo (puede haberse movido o borrado): " + e.getMessage(), e);
        }
    }

    /** Borra un temporal creado por stageFile, una vez que la página leyó el archivo. */
    @PluginMethod
    public void release(PluginCall call) {
        String path = call.getString("path");
        try {
            if (path != null) {
                File f = new File(path).getCanonicalFile();
                if (stageDir().getCanonicalFile().equals(f.getParentFile())) //noinspection ResultOfMethodCallIgnored
                    f.delete();
            }
        } catch (Exception ignored) { /* se borra al iniciar la próxima vez */ }
        call.resolve();
    }

    @PluginMethod
    public void write(PluginCall call) {
        String uri = call.getString("uri");
        if (uri == null || (call.getString("data") == null && call.getString("path") == null)) { call.reject("Faltan datos"); return; }
        try {
            long n = writePayload(call, Uri.parse(uri));
            JSObject r = new JSObject();
            r.put("uri", uri);
            r.put("bytes", n);
            call.resolve(r);
        } catch (Exception e) {
            call.reject("No se pudo guardar en el archivo original: " + e.getMessage(), e);
        }
    }

    @PluginMethod
    public void saveAs(PluginCall call) {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(call.getString("mime", "application/pdf"));
        i.putExtra(Intent.EXTRA_TITLE, call.getString("name", "documento.pdf"));
        startActivityForResult(call, i, "onSaveAsResult");
    }

    @ActivityCallback
    private void onSaveAsResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            discardStaged(call);
            call.resolve(new JSObject());
            return;
        }
        Uri uri = result.getData().getData();
        new Thread(() -> {
            try {
                persist(uri);
                long n = writePayload(call, uri);
                JSObject r = new JSObject();
                r.put("uri", uri.toString());
                r.put("name", displayName(uri));
                r.put("bytes", n);
                call.resolve(r);
            } catch (Exception e) {
                call.reject("No se pudo guardar: " + e.getMessage(), e);
            }
        }).start();
    }

    // ---------- Compartir e imprimir ----------

    @PluginMethod
    public void share(PluginCall call) {
        try {
            String name = sanitize(call.getString("name", "documento.pdf"));
            File dir = new File(getContext().getCacheDir(), "compartir");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File f = new File(dir, name);
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(payload(call));
            }
            discardStaged(call);
            Uri uri = FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".fileprovider", f);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType(call.getString("mime", "application/pdf"));
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_SUBJECT, name);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(send, "Compartir " + name);
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getActivity().startActivity(chooser);
            call.resolve();
        } catch (Exception e) {
            call.reject("No se pudo compartir: " + e.getMessage(), e);
        }
    }

    @PluginMethod
    public void print(PluginCall call) {
        final byte[] pdf;
        try { pdf = payload(call); discardStaged(call); }
        catch (Exception e) { call.reject("No se pudo preparar la impresión: " + e.getMessage(), e); return; }
        final String name = call.getString("name", "documento.pdf");
        getActivity().runOnUiThread(() -> {
            PrintManager pm = (PrintManager) getActivity().getSystemService(android.content.Context.PRINT_SERVICE);
            pm.print(name, new PrintDocumentAdapter() {
                @Override
                public void onLayout(PrintAttributes oldA, PrintAttributes newA, CancellationSignal cancel, LayoutResultCallback cb, Bundle extras) {
                    if (cancel.isCanceled()) { cb.onLayoutCancelled(); return; }
                    cb.onLayoutFinished(new PrintDocumentInfo.Builder(name)
                            .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).build(), true);
                }

                @Override
                public void onWrite(PageRange[] pages, ParcelFileDescriptor dest, CancellationSignal cancel, WriteResultCallback cb) {
                    try (OutputStream out = new FileOutputStream(dest.getFileDescriptor())) {
                        out.write(pdf);
                        cb.onWriteFinished(new PageRange[]{PageRange.ALL_PAGES});
                    } catch (Exception e) {
                        cb.onWriteFailed(e.getMessage());
                    }
                }
            }, null);
            call.resolve();
        });
    }

    // ---------- Escáner de documentos (ML Kit) ----------

    @PluginMethod
    public void scan(PluginCall call) {
        GmsDocumentScannerOptions options = new GmsDocumentScannerOptions.Builder()
                .setGalleryImportAllowed(call.getBoolean("gallery", true))
                .setPageLimit(call.getInt("pageLimit", 50))
                .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                .build();
        GmsDocumentScanner scanner = GmsDocumentScanning.getClient(options);
        pendingScan = call;
        scanner.getStartScanIntent(getActivity())
                .addOnSuccessListener(sender -> scanLauncher.launch(new IntentSenderRequest.Builder(sender).build()))
                .addOnFailureListener(e -> {
                    pendingScan = null;
                    call.reject("El escáner de Google no está disponible en este dispositivo: " + e.getMessage(), e);
                });
    }

    private void onScanResult(ActivityResult result) {
        PluginCall call = pendingScan;
        pendingScan = null;
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK) {
            JSObject r = new JSObject();
            r.put("pages", new JSArray());
            call.resolve(r);
            return;
        }
        GmsDocumentScanningResult res = GmsDocumentScanningResult.fromActivityResultIntent(result.getData());
        new Thread(() -> {
            try {
                JSArray pages = new JSArray();
                if (res != null && res.getPages() != null) {
                    for (GmsDocumentScanningResult.Page p : res.getPages()) {
                        // la imagen se entrega como temporal (path) que la página lee en binario, no en base64
                        JSObject page = stageFile(p.getImageUri());
                        BitmapFactory.Options o = new BitmapFactory.Options();
                        o.inJustDecodeBounds = true;
                        BitmapFactory.decodeFile(page.getString("path"), o);
                        page.put("width", o.outWidth);
                        page.put("height", o.outHeight);
                        pages.put(page);
                    }
                }
                JSObject r = new JSObject();
                r.put("pages", pages);
                call.resolve(r);
            } catch (Exception e) {
                call.reject("No se pudieron leer las páginas escaneadas: " + e.getMessage(), e);
            }
        }).start();
    }

    // ---------- OCR (ML Kit, sin conexión) ----------

    @PluginMethod
    public void ocr(PluginCall call) {
        try {
            String path = call.getString("path");
            Bitmap bmp;
            if (path != null) {
                // imagen escaneada entregada como temporal (solo se aceptan rutas de esa carpeta)
                File f = new File(path).getCanonicalFile();
                if (!stageDir().getCanonicalFile().equals(f.getParentFile())) { call.reject("Ruta no permitida"); return; }
                bmp = BitmapFactory.decodeFile(f.getAbsolutePath());
            } else {
                byte[] bytes = Base64.decode(call.getString("data", ""), Base64.DEFAULT);
                bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            }
            if (bmp == null) { call.reject("Imagen no válida"); return; }
            if (recognizer == null) recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
            final int w = bmp.getWidth(), h = bmp.getHeight();
            recognizer.process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener(text -> {
                        JSArray words = new JSArray();
                        for (Text.TextBlock b : text.getTextBlocks())
                            for (Text.Line l : b.getLines())
                                for (Text.Element el : l.getElements()) {
                                    Rect r = el.getBoundingBox();
                                    if (r == null) continue;
                                    JSObject wd = new JSObject();
                                    wd.put("t", el.getText());
                                    wd.put("x", r.left);
                                    wd.put("y", r.top);
                                    wd.put("w", r.width());
                                    wd.put("h", r.height());
                                    words.put(wd);
                                }
                        JSObject out = new JSObject();
                        out.put("text", text.getText());
                        out.put("words", words);
                        out.put("width", w);
                        out.put("height", h);
                        call.resolve(out);
                    })
                    .addOnFailureListener(e -> call.reject("OCR falló: " + e.getMessage(), e));
        } catch (Exception e) {
            call.reject("OCR falló: " + e.getMessage(), e);
        }
    }

    // ---------- Certificados instalados en Android (firma digital) ----------
    // El certificado se instala en Ajustes → Seguridad → Instalar desde almacenamiento →
    // «Certificado de usuario de VPN y app». La clave privada queda en el almacén del sistema:
    // aquí solo se firma el resumen que envía la interfaz, nunca se exporta la clave.

    @PluginMethod
    public void chooseCertificate(PluginCall call) {
        String preset = call.getString("alias", "");
        getActivity().runOnUiThread(() -> KeyChain.choosePrivateKeyAlias(getActivity(), alias -> {
            if (alias == null) { call.resolve(new JSObject()); return; } // el usuario canceló
            new Thread(() -> resolveCertificate(call, alias)).start();
        }, new String[]{"RSA", "EC"}, null, null, preset == null || preset.isEmpty() ? null : preset));
    }

    @PluginMethod
    public void getCertificate(PluginCall call) {
        String alias = call.getString("alias");
        if (alias == null || alias.isEmpty()) { call.reject("Falta el certificado"); return; }
        new Thread(() -> resolveCertificate(call, alias)).start();
    }

    @PluginMethod
    public void signWithCertificate(PluginCall call) {
        String alias = call.getString("alias");
        String data = call.getString("data");
        if (alias == null || data == null) { call.reject("Faltan datos"); return; }
        new Thread(() -> {
            try {
                JSObject r = new JSObject();
                r.put("signature", Base64.encodeToString(
                        AndroidCertificates.sign(getContext(), alias, Base64.decode(data, Base64.DEFAULT)), Base64.NO_WRAP));
                call.resolve(r);
            } catch (Exception e) {
                call.reject(e.getMessage() == null ? "No se pudo firmar con el certificado" : e.getMessage(), e);
            }
        }).start();
    }

    private void resolveCertificate(PluginCall call, String alias) {
        try {
            X509Certificate[] chain = AndroidCertificates.chain(getContext(), alias);
            JSArray arr = new JSArray();
            for (X509Certificate c : chain) arr.put(Base64.encodeToString(c.getEncoded(), Base64.NO_WRAP));
            X509Certificate leaf = chain[0];
            JSObject r = new JSObject();
            r.put("alias", alias);
            r.put("chain", arr);
            r.put("keyType", leaf.getPublicKey().getAlgorithm());
            r.put("subject", leaf.getSubjectX500Principal().getName());
            r.put("issuer", leaf.getIssuerX500Principal().getName());
            r.put("notBefore", leaf.getNotBefore().getTime());
            r.put("notAfter", leaf.getNotAfter().getTime());
            call.resolve(r);
        } catch (Exception e) {
            call.reject(e.getMessage() == null ? "No se pudo leer el certificado" : e.getMessage(), e);
        }
    }

    // ---------- Confianza de firmas ----------
    // Valida la cadena del firmante contra los certificados de CA del teléfono (del sistema y los que
    // instaló el usuario, p. ej. la raíz del SAR). No consulta revocación.

    @PluginMethod
    public void verifyChain(PluginCall call) {
        JSArray arr = call.getArray("certs");
        String leafSerial = call.getString("leafSerial", "");
        Double time = call.getDouble("time");
        if (arr == null) { call.reject("Faltan certificados"); return; }
        new Thread(() -> {
            JSObject r = new JSObject();
            try {
                CertificateFactory cf = CertificateFactory.getInstance("X.509");
                List<X509Certificate> all = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++)
                    all.add((X509Certificate) cf.generateCertificate(new java.io.ByteArrayInputStream(Base64.decode(arr.getString(i), Base64.DEFAULT))));
                X509Certificate leaf = null;
                for (X509Certificate c : all) if (stripZeros(c.getSerialNumber().toString(16)).equalsIgnoreCase(stripZeros(leafSerial))) leaf = c;
                if (leaf == null && !all.isEmpty()) leaf = all.get(0);
                if (leaf == null) throw new Exception("La firma no incluye certificados.");
                // cadena ordenada desde el firmante, sin la raíz autofirmada (el ancla la aporta el almacén)
                List<X509Certificate> path = new ArrayList<>();
                X509Certificate cur = leaf;
                while (cur != null && path.size() < 8 && !cur.getSubjectX500Principal().equals(cur.getIssuerX500Principal())) {
                    path.add(cur);
                    X509Certificate next = null;
                    for (X509Certificate c : all) if (c != cur && c.getSubjectX500Principal().equals(cur.getIssuerX500Principal())) next = c;
                    cur = next;
                }
                if (path.isEmpty()) path.add(leaf);
                KeyStore ks = KeyStore.getInstance("AndroidCAStore");
                ks.load(null, null);
                PKIXParameters params = new PKIXParameters(ks);
                params.setRevocationEnabled(false);
                if (time != null) params.setDate(new java.util.Date(time.longValue()));
                CertPath cp = cf.generateCertPath(path);
                PKIXCertPathValidatorResult res = (PKIXCertPathValidatorResult) CertPathValidator.getInstance("PKIX").validate(cp, params);
                X509Certificate anchor = res.getTrustAnchor().getTrustedCert();
                JSArray names = new JSArray();
                for (X509Certificate c : path) names.put(cn(c));
                if (anchor != null) names.put(cn(anchor));
                r.put("trusted", true);
                r.put("root", anchor != null ? cn(anchor) : "");
                r.put("chain", names);
            } catch (Exception e) {
                r.put("trusted", false);
                r.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
            call.resolve(r);
        }).start();
    }

    private static String stripZeros(String s) { return s == null ? "" : s.replaceFirst("^0+", ""); }

    private static String cn(X509Certificate c) {
        String dn = c.getSubjectX500Principal().getName();
        for (String part : dn.split("(?<!\\\\),")) { // comas no escapadas
            String p = part.trim();
            if (p.toUpperCase().startsWith("CN=")) return p.substring(3);
        }
        return dn;
    }

    // ---------- Servidor de marca de tiempo (RFC 3161) ----------
    // La interfaz arma la solicitud; aquí solo se reenvía (el WebView no puede por CORS / http).

    @PluginMethod
    public void tsaRequest(PluginCall call) {
        String url = call.getString("url"), data = call.getString("data"), auth = call.getString("auth", "");
        if (url == null || data == null || !(url.startsWith("http://") || url.startsWith("https://"))) { call.reject("Servidor de marca de tiempo no válido"); return; }
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                byte[] q = Base64.decode(data, Base64.DEFAULT);
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(20000); c.setReadTimeout(30000);
                c.setRequestMethod("POST"); c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/timestamp-query");
                c.setRequestProperty("Accept", "application/timestamp-reply");
                if (auth != null && !auth.isEmpty()) c.setRequestProperty("Authorization", "Basic " + auth);
                try (OutputStream os = c.getOutputStream()) { os.write(q); }
                int code = c.getResponseCode();
                if (code < 200 || code >= 300) throw new Exception("El servidor de marca de tiempo respondió " + code + ".");
                byte[] body;
                try (InputStream is = c.getInputStream()) { body = readAll(is); }
                JSObject r = new JSObject();
                r.put("data", Base64.encodeToString(body, Base64.NO_WRAP));
                call.resolve(r);
            } catch (Exception e) {
                String m = e.getMessage();
                call.reject(m != null && m.startsWith("El servidor") ? m : "No se pudo contactar el servidor de marca de tiempo" + (m == null ? "" : ": " + m), e);
            } finally {
                if (c != null) c.disconnect();
            }
        }).start();
    }

    /** Descarga para la validación a largo plazo de firmas (OCSP, CRL, certificados de emisores). */
    @PluginMethod
    public void httpRequest(PluginCall call) {
        String url = call.getString("url"), method = call.getString("method", "GET"), type = call.getString("contentType", "application/octet-stream"), data = call.getString("data", "");
        if (url == null || !(url.startsWith("http://") || url.startsWith("https://")) || !("GET".equals(method) || "POST".equals(method))) { call.reject("Dirección no válida"); return; }
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(20000); c.setReadTimeout(30000); c.setInstanceFollowRedirects(true);
                c.setRequestMethod(method);
                if ("POST".equals(method)) {
                    byte[] q = Base64.decode(data, Base64.DEFAULT);
                    if (q.length > 65536) throw new Exception("Solicitud demasiado grande");
                    c.setDoOutput(true); c.setRequestProperty("Content-Type", type);
                    try (OutputStream os = c.getOutputStream()) { os.write(q); }
                }
                int code = c.getResponseCode();
                if (code < 200 || code >= 300) throw new Exception(new URL(url).getHost() + " respondió " + code + ".");
                byte[] body;
                try (InputStream is = c.getInputStream()) { body = readAll(is); }
                if (body.length > 20 * 1024 * 1024) throw new Exception("La respuesta es demasiado grande.");
                JSObject r = new JSObject();
                r.put("data", Base64.encodeToString(body, Base64.NO_WRAP));
                call.resolve(r);
            } catch (Exception e) {
                call.reject(e.getMessage() != null ? e.getMessage() : "No se pudo descargar", e);
            } finally {
                if (c != null) c.disconnect();
            }
        }).start();
    }

    // ---------- Leer en voz alta (el WebView de Android no trae síntesis de voz) ----------
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private final java.util.Map<String, PluginCall> ttsCalls = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.List<Runnable> ttsWaiting = new java.util.ArrayList<>();

    private void withTts(Runnable r) {
        if (tts != null && ttsReady) { r.run(); return; }
        synchronized (ttsWaiting) { ttsWaiting.add(r); }
        if (tts != null) return;
        tts = new TextToSpeech(getContext(), status -> {
            ttsReady = status == TextToSpeech.SUCCESS;
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) { }
                @Override public void onDone(String id) { PluginCall c = ttsCalls.remove(id); if (c != null) c.resolve(); }
                @Override public void onError(String id) { PluginCall c = ttsCalls.remove(id); if (c != null) c.reject("No se pudo leer el texto"); }
                @Override public void onStop(String id, boolean interrupted) { PluginCall c = ttsCalls.remove(id); if (c != null) c.resolve(); }
            });
            java.util.List<Runnable> run;
            synchronized (ttsWaiting) { run = new java.util.ArrayList<>(ttsWaiting); ttsWaiting.clear(); }
            for (Runnable x : run) x.run();
        });
    }

    @PluginMethod
    public void ttsSpeak(PluginCall call) {
        String text = call.getString("text", ""), lang = call.getString("lang", "es-HN");
        double rate = call.getDouble("rate", 1.0);
        withTts(() -> {
            if (!ttsReady) { call.reject("Este teléfono no tiene un motor de voz disponible."); return; }
            java.util.Locale loc = java.util.Locale.forLanguageTag(lang);
            if (tts.isLanguageAvailable(loc) < TextToSpeech.LANG_AVAILABLE) loc = new java.util.Locale(loc.getLanguage());
            tts.setLanguage(loc);
            tts.setSpeechRate((float) Math.max(0.5, Math.min(2.5, rate)));
            String id = java.util.UUID.randomUUID().toString();
            ttsCalls.put(id, call);
            if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) { ttsCalls.remove(id); call.reject("No se pudo leer el texto"); }
        });
    }

    @PluginMethod
    public void ttsStop(PluginCall call) {
        if (tts != null) tts.stop();
        for (PluginCall c : ttsCalls.values()) c.resolve();
        ttsCalls.clear();
        call.resolve();
    }

    @Override
    protected void handleOnDestroy() {
        if (tts != null) { tts.stop(); tts.shutdown(); tts = null; }
        super.handleOnDestroy();
    }

    // ---------- Utilidades ----------

    private void persist(Uri uri) {
        try {
            getContext().getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Exception ignored) {
            try {
                getContext().getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored2) {
                // el proveedor no ofrece permisos persistentes; el archivo se abre igual en esta sesión
            }
        }
    }

    private JSObject fileInfo(Uri uri, boolean withData) throws Exception {
        JSObject f = new JSObject();
        f.put("uri", uri.toString());
        f.put("name", displayName(uri));
        String mime = getContext().getContentResolver().getType(uri);
        f.put("mime", mime == null ? "" : mime);
        if (withData) f.put("data", Base64.encodeToString(readAll(uri), Base64.NO_WRAP));
        return f;
    }

    private String displayName(Uri uri) {
        String name = null;
        try (Cursor c = getContext().getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) name = c.getString(0);
        } catch (Exception ignored) {
            // sin nombre disponible
        }
        if (name == null) name = uri.getLastPathSegment();
        return name == null ? "documento.pdf" : name;
    }

    private byte[] readAll(Uri uri) throws Exception {
        try (InputStream in = getContext().getContentResolver().openInputStream(uri)) {
            if (in == null) throw new Exception("No se pudo abrir " + uri);
            return readAll(in);
        }
    }

    /* ---------- Archivos temporales para pasar documentos a la página ----------
       Antes el archivo viajaba en base64 dentro del mensaje del puente (un PDF de 30 MB eran ~40 MB de texto,
       copiados varias veces): lento y con riesgo de agotar la memoria del WebView. Ahora se copia a un temporal
       y la página lo lee en binario por el servidor local de Capacitor; luego lo borra con release(). */
    private File stageDir() {
        File d = new File(getContext().getCacheDir(), "abrir");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    private JSObject stageFile(Uri uri) throws Exception {
        JSObject f = fileInfo(uri, false);
        String name = f.getString("name", "documento.pdf");
        int dot = name.lastIndexOf('.');
        String ext = dot > 0 ? name.substring(dot).replaceAll("[^A-Za-z0-9.]", "") : "";
        File out = new File(stageDir(), java.util.UUID.randomUUID().toString() + ext);
        long n = 0;
        try (InputStream in = getContext().getContentResolver().openInputStream(uri); FileOutputStream os = new FileOutputStream(out)) {
            if (in == null) throw new Exception("No se pudo abrir " + uri);
            byte[] buf = new byte[262144];
            int k;
            while ((k = in.read(buf)) > 0) { os.write(buf, 0, k); n += k; }
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw e;
        }
        f.put("path", out.getAbsolutePath());
        f.put("size", n);
        return f;
    }

    private static void purgeDir(File dir, long olderThanMs) {
        File[] list = dir.listFiles();
        if (list == null) return;
        long now = System.currentTimeMillis();
        for (File f : list) if (f.isFile() && now - f.lastModified() >= olderThanMs) //noinspection ResultOfMethodCallIgnored
            f.delete();
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    /* ---------- Datos que la página manda a Android ----------
       La página primero escribe el archivo en un temporal (stageWrite, por partes) y después llama a
       write/saveAs/share/print solo con su ruta. Así el PDF nunca queda dentro de la llamada que abre el
       selector «Guardar como»: Capacitor guarda los datos de esa llamada en el estado de la ventana al
       pasar a segundo plano, y con más de ~1 MB Android cerraba la app (o, si la recreaba, los datos se
       perdían y quedaba un archivo de 0 bytes). */
    private File saveDir() {
        File d = new File(getContext().getCacheDir(), "guardar");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    private File stagedOut(String path) throws Exception {
        File f = new File(path).getCanonicalFile();
        if (!saveDir().getCanonicalFile().equals(f.getParentFile())) throw new SecurityException("Ruta no permitida");
        return f;
    }

    @PluginMethod
    public void stageWrite(PluginCall call) {
        String path = call.getString("path");
        String data = call.getString("data", "");
        try {
            File f = path == null ? new File(saveDir(), java.util.UUID.randomUUID().toString() + ".bin") : stagedOut(path);
            try (FileOutputStream os = new FileOutputStream(f, path != null)) { os.write(Base64.decode(data, Base64.DEFAULT)); }
            JSObject r = new JSObject();
            r.put("path", f.getAbsolutePath());
            r.put("bytes", f.length());
            call.resolve(r);
        } catch (Exception e) {
            call.reject("No se pudo preparar el archivo: " + e.getMessage(), e);
        }
    }

    /** Bytes enviados por la página: del temporal (path) o, en versiones anteriores, en base64 (data). */
    private byte[] payload(PluginCall call) throws Exception {
        String path = call.getString("path");
        if (path == null) return Base64.decode(call.getString("data", ""), Base64.DEFAULT);
        try (InputStream in = new java.io.FileInputStream(stagedOut(path))) { return readAll(in); }
    }

    /** Escribe en el destino lo que mandó la página y devuelve cuántos bytes quedaron escritos. */
    private long writePayload(PluginCall call, Uri uri) throws Exception {
        String path = call.getString("path");
        if (path == null) { byte[] b = Base64.decode(call.getString("data", ""), Base64.DEFAULT); writeTo(uri, b); return b.length; }
        File src = stagedOut(path);
        if (!src.exists()) throw new Exception("El archivo preparado ya no existe. Vuelva a guardar.");
        long n = 0;
        try (InputStream in = new java.io.FileInputStream(src); OutputStream out = getContext().getContentResolver().openOutputStream(uri, "wt")) {
            if (out == null) throw new Exception("No se pudo escribir en " + uri);
            byte[] buf = new byte[262144];
            int k;
            while ((k = in.read(buf)) > 0) { out.write(buf, 0, k); n += k; }
        }
        if (n != src.length()) throw new Exception("El archivo quedó incompleto (" + n + " de " + src.length() + " bytes).");
        //noinspection ResultOfMethodCallIgnored
        src.delete();
        return n;
    }

    private void discardStaged(PluginCall call) {
        try { String path = call.getString("path"); if (path != null) //noinspection ResultOfMethodCallIgnored
            stagedOut(path).delete(); } catch (Exception ignored) { }
    }

    private void writeTo(Uri uri, byte[] bytes) throws Exception {
        try (OutputStream out = getContext().getContentResolver().openOutputStream(uri, "wt")) {
            if (out == null) throw new Exception("No se pudo escribir en " + uri);
            out.write(bytes);
        }
    }

    private static String sanitize(String name) {
        return name.replaceAll("[\\\\/:*?\"<>|]", "_");
    }
}
