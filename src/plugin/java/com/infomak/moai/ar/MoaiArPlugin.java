package com.infomak.moai.ar;

import com.infomak.moai.contract.DrmInfo;
import com.infomak.moai.contract.IPlugin;
import com.infomak.moai.contract.PluginChannel;
import com.infomak.moai.contract.PluginManifest;
import com.infomak.moai.contract.ResolveRequest;
import com.infomak.moai.contract.ResolveResult;

import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Plugin .dex v1 — catálogo optimizado (canales operativos desde master.json de pascua).
 *
 * v1.8.1:
 *  - Flow: valida el token antes de cachearlo. Si el edge asignado rechaza
 *    la URL final (403/503), prueba los seeds históricos y, si ninguno anda,
 *    usa seeds de respaldo que caen en el pool -hr (operativo desde redes
 *    con IP bloqueada por Flow, p.ej. Starlink). Si nada valida, conserva
 *    el comportamiento anterior.
 *
 * v1.8.0:
 *  - Logos por tema: logoLight / logoDark en manifest.json, servidos desde
 *    assets/logos/{light,dark}/<id>.png (tools/build_logos.py). "logo" sin
 *    cambios: las versiones actuales de moai3 siguen igual.
 *
 * v1.7.2:
 *  - Logos Wikimedia: Special:FilePath (HTML wiki) -> thumb.php PNG.
 *
 * v1.7.0:
 *  - Soporte de banderas de países en formato PNG (assets/flags/{pais}.png).
 *  - Campo 'flag' provisto a nivel de cada canal en PluginChannel y manifest.json.
 *
 * v1.6.1:
 *  - Se quita Argentinisima Satelital (HLS de Sersat). Queda Argentinísima
 *    de Flow (ClearKey).
 *
 * v1.6.0:
 *  - Fusión con moaiplug_free: +104 canales nuevos (interiores, radios, series
 *    internacionales y musicales). En todo duplicado gana el catálogo AR: los
 *    canales importados se deduplican por id, URL o identidad del canal.
 *  - resolve() ya no fuerza DASH: clasifica HLS (.m3u8), DASH (.mpd), MPEG-TS
 *    (.ts) y "directo" (progresivos/radios), que es lo que espera moai3.
 *
 * v1.5.1:
 *  - Saneamiento de logos: 22 URLs rotas corregidas/eliminadas, 0 logos caidos.
 *    Wikimedia Special:FilePath (HTML wiki) -> thumb.php PNG (14).
 *    4 archivos renombrados en Commons -> URL nueva (Construir TV, SNT,
 *    Paravision, Paraguay TV). 8 logos muertos -> "" (la app usa el default).
 *    Percent-encoding de paths con no-ASCII (ej. "CNN_en_Espanol.png").
 *
 * v1.5.0:
 *  - Saneamiento y depuración completa de catálogo: exclusión de 50 canales con enlaces
 *    muertos (404), feeds temporales inactivos, servidores apagados y bloqueos de CDN.
 *  - Garantía de catálogo 100% operativo para moai3.
 *
 * v1.4.1:
 *  - Soporte de tag "ar" en manifest para identificación visual en moai3.
 *
 * v1.4.0:
 *  - Reorganización completa de categorías (Aire, Interior, Deportes, Radios, etc.).
 *  - Corrección de países (Brasil, Canadá, Internacional).
 *  - Ordenamiento lógico por importancia y relevancia de canales en cada categoría.
 *  - Actualización masiva de logos hacia CDN GitHub Raw tv-logos.
 *
 * v1.3.2:
 *  - Saneamiento y sustitución de URLs de logos caídas (403 Cloudflare) por fuentes estables CDN.
 *
 * v1.3.1:
 *  - Soporte de ClearKey DRM inline (data URI JSON) local sin depender de servidor externo.
 *
 * v1.3.0:
 *  - Catálogo íntegro generado por tools/generate_catalog.py.
 *  - resolve() genérico por canal: decide HLS / DASH / FLOW / ClearKey
 *    (inline kid:k convertido a licencia feemon: el motor solo sabe "clearkey").
 *
 * v1.2.1:
 *  - unicanal_flow: seed Viajar/chromecast (edge-liveXX responde, cde-py 403)
 *    + keyid femon correcto (7d798b4e) del MPD CDN real.
 *
 * v1.2:
 *  - canal_7_salta  → HLS directo (sin DRM)
 *  - caze_fhd       → DASH CENC + ClearKey (licencia femon vía POST)
 *  - unicanal_flow  → Flow CDN token (tok_) + DASH CENC + ClearKey femon
 *
 * El plugin SOLO resuelve la señal; el motor la reproduce.
 */
public final class MoaiArPlugin implements IPlugin {

    private static final String DEFAULT_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36";
    private static final String FORMAT_HLS = "hls";
    private static final String FORMAT_DASH = "dash";
    private static final String FORMAT_MPEGTS = "mpegts";
    /** Sin pista: ExoPlayer deduce el tipo por el Content-Type de la respuesta. */
    private static final String FORMAT_DIRECTO = "directo";

    // ---- Flow token CDN (fiel a FlowTokenManager.DEFAULT_SEED_URLS) ----
    // El orden replica EXACTAMENTE FlowTokenManager.DEFAULT_SEED_URLS: la
    // semilla chromecast/Viajar cae en edge-liveXX (responde), mientras cdn-py
    // cae en edgeXX-cde-py (403 en el dispositivo).
    private static final String[] FLOW_SEED_URLS = {
        "https://chromecast.cvattv.com.ar/live/c6eds/Viajar/SA_Live_dash_cenc/Viajar.mpd",
        "https://cdn-py.cvattv.com.ar/live/c6eds/EWTN/SA_Live_dash_enc/EWTN.mpd",
        "https://cdn-py.cvattv.com.ar/live/c4eds/UNICANAL_C4/SA_Live_dash_enc/UNICANAL_C4.mpd",
        "https://cdn-py.cvattv.com.ar/live/c4eds/TELEFUTURO_C4/SA_Live_dash_enc/TELEFUTURO_C4.mpd",
    };

    // Seeds de respaldo (v1.8.1): caen en el pool edge-liveXX-hr, que responde
    // con token válido incluso cuando el edge normal (-sl) rechaza la IP.
    // Solo se usan si los seeds normales no superan la validación 2xx.
    private static final String[] FLOW_FALLBACK_SEED_URLS = {
        "https://cdn.cvattv.com.ar/live/c7eds/C5N/SA_Live_dash_cenc/C5N.mpd",
        "https://cdn.cvattv.com.ar/live/c3eds/ESPNHD/SA_Live_dash_cenc/ESPNHD.mpd",
        "https://cdn.cvattv.com.ar/live/c6eds/Canal_90/SA_Live_dash_cenc/Canal_90.mpd",
    };

    private static final int MAX_REDIRECTS = 5;

    /** Regex para extraer tok_[...] del path (fiel a FlowTokenManager.TOK_PATTERN). */
    private static final Pattern TOK_PATTERN = Pattern.compile("/(tok_[^/]+)");
    /** Regex para extraer path relativo del canal (fiel a FlowTokenManager.PATH_PATTERN). */
    private static final Pattern PATH_PATTERN  = Pattern.compile("(live/c\\d+eds/[^?#]*)");
    private static final Pattern PATH_PATTERN_ALT = Pattern.compile("(c\\d+eds/[^?#]*)");

    // ---- hosts / marcadores para detectar el sistema de cada canal ----
    private static final String[] FLOW_MARKERS = {
        "cvattv.com.ar", "cvattv.com.py", "flow.com.ar", "flow.com.py",
        "cdn-token.app.flow.com.ar",
    };

    // ---- Estado cacheado del token (volatile en Java; usamos synchronized) ----
    private static String sCachedHost;
    private static String sCachedTok;
    private static long   sCachedAt;
    private static long   sCachedTtl;

    private static final List<PluginChannel> CANALES;
    static {
        List<PluginChannel> list = new ArrayList<PluginChannel>();
        for (MoaiCatalog.Entrada e : MoaiCatalog.all()) {
            list.add(new PluginChannel(
                e.id, e.nombre, e.logo, e.categoria, e.pais));
        }
        CANALES = list;
    }

    public MoaiArPlugin() {
    }

    @Override
    public PluginManifest manifest() {
        return new PluginManifest(
            "moai_ar",
            "Moai Argentina",
            "1.8.1",
            1,
            1,
            CANALES,
            "com.infomak.moai.ar.MoaiArPlugin");
    }

    @Override
    public ResolveResult resolve(ResolveRequest request) {
        final String channelId = request.getChannelId();
        final MoaiCatalog.Entrada e = MoaiCatalog.byId(channelId);
        if (e == null) {
            throw new IllegalArgumentException("MoaiAr: canal desconocido " + channelId);
        }

        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("User-Agent", DEFAULT_UA);
        for (Map.Entry<String, String> h : e.headers.entrySet()) {
            headers.put(h.getKey(), h.getValue());
        }

        String url = e.url;
        final boolean flow = isFlow(e.url);
        if (flow) {
            String[] token = getFreshToken();
            if (token == null) {
                throw new RuntimeException("MoaiAr: no se obtuvo token Flow CDN");
            }
            final String relPath = extractRelativePath(e.url);
            url = "https://" + token[0] + "/" + token[1] + "/" + relPath;
            // Headers para la CDN Flow (fiel a hydrateFlowHeaders / chooseHeaders).
            headers.put("Origin",  "https://portal.app.flow.com.ar");
            headers.put("Referer", "https://portal.app.flow.com.ar/");
        }

        final String format = formatFor(url);

        DrmInfo drm = drmFor(e.drm);

        return new ResolveResult(url, headers, drm, format, 0L);
    }

    /**
     * Tipo de medio que espera moai3 ("hls" | "dash" | "mpegts" | "directo").
     * Antes todo lo que no era .m3u8 se marcaba DASH, lo que rompía los streams
     * progresivos (MP4) y las radios AAC; "directo" deja que ExoPlayer deduzca
     * el tipo por el Content-Type (radios y URLs que redirigen a un m3u8).
     */
    private static String formatFor(String url) {
        String path = url;
        int cut = path.indexOf('?');
        if (cut >= 0) path = path.substring(0, cut);
        cut = path.indexOf('#');
        if (cut >= 0) path = path.substring(0, cut);
        final String lower = path.toLowerCase();
        if (lower.endsWith(".m3u8") || lower.endsWith(".m3u")) return FORMAT_HLS;
        if (lower.endsWith(".mpd")) return FORMAT_DASH;
        if (lower.endsWith(".ts")) return FORMAT_MPEGTS;
        return FORMAT_DIRECTO;
    }

    // ------------------------------------------------------------------ DRM
    /**
     * Convierte la licencia del catálogo a un [DrmInfo].
     *  - '' -> null (sin DRM).
     *  - URL ya formada (femon/Widevine) -> se pasa tal cual (clearkey).
     *  - 'kid:<b64url>,k:<b64url>' -> data:application/json inline con claves ClearKey
     *    (el motor de moai3 lo consume mediante LocalMediaDrmCallback sin red).
     */
    private static DrmInfo drmFor(String drm) {
        if (drm == null || drm.trim().isEmpty()) return null;
        final String d = drm.trim();

        // URL externa ya formada (femon/Widevine) -> se pasa tal cual.
        if (d.startsWith("https://") || d.startsWith("http://")) {
            return new DrmInfo("clearkey", d);
        }

        // Formato kid:<b64url>,k:<b64url> -> ClearKey JSON inline
        String kid = null;
        String key = null;
        for (String part : d.split(",")) {
            part = part.trim();
            if (part.startsWith("kid:")) {
                kid = part.substring(4).trim();
            } else if (part.startsWith("k:")) {
                key = part.substring(2).trim();
            } else if (part.startsWith("keyid:")) {
                kid = part.substring(6).trim();
            } else if (part.startsWith("key:")) {
                key = part.substring(4).trim();
            }
        }
        // Un caso raro del catálogo: "DDl3j-j7T5-FdAFrPUri7Q,k:..." (sin prefijo kid:)
        if (kid == null && !d.contains("k:")) {
            kid = d;
        }
        if (kid == null || key == null) return null;

        String json = "{\"keys\":[{\"kty\":\"oct\",\"k\":\"" + key + "\",\"kid\":\"" + kid + "\"}],\"type\":\"temporary\"}";
        return new DrmInfo("clearkey", "data:application/json," + json);
    }

    /** base64url (sin padding) -> hex. */
    private static String b64urlToHex(String s) {
        final String alphabet =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        int bits = 0;
        int accum = 0;
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            int val = alphabet.indexOf(s.charAt(i));
            if (val < 0) continue;
            accum = (accum << 6) | val;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                hex.append(String.format("%02x", (accum >> bits) & 0xff));
            }
        }
        return hex.toString();
    }

    // ------------------------------------------------------------------ FLOW
    private static boolean isFlow(String url) {
        final String lower = url.toLowerCase();
        for (String marker : FLOW_MARKERS) {
            if (lower.contains(marker)) return true;
        }
        return false;
    }

    /**
     * Devuelve [host, tok] cacheando por ~45-60 s (fiel a FlowTokenManager).
     *
     * v1.8.1: valida la URL final del seed antes de cachear:
     *   1) seeds históricos (camino normal),
     *   2) seeds de respaldo que caen en edges -hr,
     *   3) si ninguno valida, primer token obtenido (comportamiento anterior).
     */
    private static synchronized String[] getFreshToken() {
        final long now = System.currentTimeMillis();
        if (sCachedHost != null && sCachedTok != null && now - sCachedAt < sCachedTtl) {
            return new String[]{ sCachedHost, sCachedTok };
        }

        final long deadline = now + 12000L;
        String[] firstCandidate = null;

        // 1) Camino normal: seeds históricos de FlowTokenManager.
        for (String seedUrl : FLOW_SEED_URLS) {
            String[] info = probeSeedSafe(seedUrl);
            if (info == null) continue;
            if (firstCandidate == null) firstCandidate = info;
            if (isTokenPlayable(info[2])) {
                return cacheToken(info[0], info[1], now);
            }
            if (System.currentTimeMillis() > deadline) break;
        }

        // 2) Respaldo: seeds que caen en el pool -hr (operativo con IP bloqueada).
        for (String seedUrl : FLOW_FALLBACK_SEED_URLS) {
            String[] info = probeSeedSafe(seedUrl);
            if (info == null) continue;
            if (firstCandidate == null) firstCandidate = info;
            if (isTokenPlayable(info[2])) {
                return cacheToken(info[0], info[1], now);
            }
            if (System.currentTimeMillis() > deadline) break;
        }

        // 3) Último recurso: primer token aunque la validación haya fallado.
        if (firstCandidate != null) {
            return cacheToken(firstCandidate[0], firstCandidate[1], now);
        }
        return null;
    }

    private static String[] cacheToken(String host, String tok, long now) {
        sCachedHost = host;
        sCachedTok  = tok;
        sCachedAt   = now;
        sCachedTtl  = 45000 + new Random().nextInt(15000);
        return new String[]{ host, tok };
    }

    /** probeSeed sin excepciones: devuelve null si el seed no entrega token. */
    private static String[] probeSeedSafe(String seedUrl) {
        try {
            return probeSeed(seedUrl);
        } catch (Exception e) {
            System.err.println("[MoaiAr] seed failed " + seedUrl + ": " + e);
            return null;
        }
    }

    /** Verifica que la URL final del seed (host + tok + path) responda 2xx. */
    private static boolean isTokenPlayable(String finalUrl) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(finalUrl).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", DEFAULT_UA);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            int code = conn.getResponseCode();
            return code >= 200 && code < 300;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Sigue redirects manualmente (max 5) con followRedirects=false,
     * como FlowTokenManager.probeSeed. Extrae tok_... del Location y
     * devuelve [host, tok, urlFinal].
     */
    private static String[] probeSeed(String seedUrl) throws Exception {
        String currentUrl = seedUrl;
        for (int hop = 0; hop < MAX_REDIRECTS; hop++) {
            HttpURLConnection conn =
                (HttpURLConnection) new URL(currentUrl).openConnection();
            try {
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent", DEFAULT_UA);
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);

                int code = conn.getResponseCode();
                String location = conn.getHeaderField("Location");

                if (location != null && !location.isEmpty()) {
                    String[] info = extractTok(location);
                    if (info != null) {
                        return new String[]{
                            info[0], info[1], resolveRelative(currentUrl, location)
                        };
                    }
                }

                if (code < 301 || code > 308) {
                    // No redirect: intenta extraer del URL actual.
                    String[] info = extractTok(currentUrl);
                    if (info != null) {
                        return new String[]{ info[0], info[1], currentUrl };
                    }
                    return null;
                }

                if (location == null || location.isEmpty()) return null;
                currentUrl = resolveRelative(currentUrl, location);
            } finally {
                conn.disconnect();
            }
        }
        return null;
    }

    /** Extrae [host, tok] de un path que contiene /tok_[...]. */
    private static String[] extractTok(String location) {
        Matcher m = TOK_PATTERN.matcher(location);
        if (!m.find()) return null;
        try {
            URL u = new URL(location);
            String host = u.getHost(); // sin puerto
            String tok  = m.group(1);
            return new String[]{ host, tok };
        } catch (Exception e) {
            return null;
        }
    }

    /** Fiel a FlowTokenManager.extractRelativePath. */
    private static String extractRelativePath(String url) {
        Matcher m = PATH_PATTERN.matcher(url);
        if (m.find()) return m.group(1);
        Matcher m2 = PATH_PATTERN_ALT.matcher(url);
        if (m2.find()) return "live/" + m2.group(1);
        return "";
    }

    private static String resolveRelative(String baseUrl, String relative) {
        if (relative.startsWith("http://") || relative.startsWith("https://")) {
            return relative;
        }
        try {
            return new URL(new URL(baseUrl), relative).toString();
        } catch (Exception e) {
            return relative;
        }
    }

    // --------------------------------------------------------- autotest (JVM)
    public static void main(String[] args) throws Exception {
        MoaiArPlugin p = new MoaiArPlugin();
        System.out.println("manifest: " + p.manifest());
        for (PluginChannel ch : p.manifest().getCanales()) {
            System.out.println("--- " + ch.getNombre() + " ---");
            ResolveResult r = p.resolve(new ResolveRequest(ch.getId(), 0));
            System.out.println("resolve: " + r);
        }
    }
}