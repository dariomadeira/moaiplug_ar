package com.infomak.moai.ar;

import com.infomak.moai.contract.DrmInfo;
import com.infomak.moai.contract.IPlugin;
import com.infomak.moai.contract.PluginChannel;
import com.infomak.moai.contract.PluginManifest;
import com.infomak.moai.contract.ResolveRequest;
import com.infomak.moai.contract.ResolveResult;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Plugin .dex v1 — catálogo optimizado (canales operativos desde master.json de pascua).
 *
 * v1.8.3:
 *  - Flow: seeds remotos dinámicos (prueba.json cifrado AES-128-ECB, cache 24 h)
 *    integrados como escalón adicional en la cascada de getFreshToken(), pasando
 *    por la misma validación MPD + init segment de v1.8.2.
 *  - Flow PY / UY: se agregan flow.com.uy y app.flow.com a FLOW_MARKERS; para
 *    canales .com.py se inyecta Origin/Referer de portal.app.flow.com.py sin
 *    pisar headers ya definidos por el canal.
 *  - Reintento ante 403: si ResolveRequest.getFallbackIndex() > 0 se invalida
 *    la caché del token Flow para forzar un token fresco.
 *
 * v1.8.2:
 *  - Flow: el CDN puede servir el MPD (.mpd) aunque el token no sirva para
 *    los segmentos. La validación ahora exige MPD 200 con XML DASH y, cuando
 *    se puede, un init segment .mp4 real. Si Google Edge Cache bloquea al JVM
 *    de escritorio ("blocked_client"; Android/Conscrypt no se bloquea), el
 *    token se acepta porque el MPD ya validó.
 *  - Respaldo por IP fija: cuando el DNS de cdn.cvattv.com.ar devuelve un nodo
 *    que responde 403 a la IP del cliente, se pide el mismo seed conectando a
 *    un redirector alternativo (SNI/Host del seed). Ese nodo entrega el 302
 *    con token válido y el CDN final (flow-cdn-gcp / qwilted) sirve los
 *    segmentos. El camino normal (DNS) se sigue intentando primero.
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

    // v1.8.2: redirectores AR alcanzables por IP fija. El DNS de
    // cdn.cvattv.com.ar puede devolver un nodo que responde 403 a la IP del
    // cliente, mientras que este nodo sigue entregando el 302 con token. Se
    // conecta por IP pero se valida SNI y certificado contra el host del seed.
    private static final String[] FLOW_REDIRECTOR_IPS = {
        "201.235.66.114",
    };

    // v1.8.3: seeds remotos cifrados (base64 + AES-128-ECB), cacheados 24 h.
    // Se consultan solo si los seeds locales no logran un token validado.
    private static final String FLOW_REMOTE_SEED_URL =
        "https://raw.githubusercontent.com/monchotv/MonchoApps/refs/heads/main/prueba.json";
    private static final String FLOW_SEED_AES_KEY = "3e1g9x52z15b2u54";
    private static final long SEEDS_TTL_MS = 86400000L;
    private static final long SEEDS_FAIL_TTL_MS = 300000L;

    // v1.8.4: cache remoto de tokens YA minteados. El token Flow no estǭ atado
    // a la IP de quien lo pidi�� (verificado: tokens pedidos desde 5 IPs AR
    // distintas reproducen MPD + init desde otra red). Un repo pǜblico refresca
    // la lista cada 6 h, as�� que cualquier usuario la usa aunque su IP no tenga
    // acceso a ningǧn redirector. Formato de tokens.txt: host|tok|exp (una l��nea).
    private static final String[] FLOW_TOKENS_URLS = {
        "https://raw.githubusercontent.com/dariomadeira/moai-flow-tokens/main/tokens.txt",
        "https://cdn.jsdelivr.net/gh/dariomadeira/moai-flow-tokens@main/tokens.txt",
        "https://raw.githubusercontent.com/dariomadeira/moai-flow-tokens/refs/heads/main/tokens.txt",
    };
    /** Path usado solo para validar un token remoto (canal estable, corto). */
    private static final String FLOW_TOKEN_PROBE_PATH =
        "live/c6eds/TelefeHD/SA_Live_dash_enc/TelefeHD.mpd";
    private static final long TOKENS_TTL_MS = 1800000L;
    private static final long TOKENS_FAIL_TTL_MS = 300000L;
    private static final Pattern JSON_STR_PATTERN = Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"");

    private static final int MAX_REDIRECTS = 5;

    /** Regex para extraer tok_[...] del path (fiel a FlowTokenManager.TOK_PATTERN). */
    private static final Pattern TOK_PATTERN = Pattern.compile("/(tok_[^/]+)");
    /** Regex para extraer path relativo del canal (fiel a FlowTokenManager.PATH_PATTERN). */
    private static final Pattern PATH_PATTERN  = Pattern.compile("(live/c\\d+eds/[^?#]*)");
    private static final Pattern PATH_PATTERN_ALT = Pattern.compile("(c\\d+eds/[^?#]*)");
    /** v1.8.2: extracción mínima del manifest para validar un segmento real. */
    private static final Pattern REP_ID_PATTERN =
        Pattern.compile("<Representation[^>]*\\bid=\"([^\"]+)\"");
    private static final Pattern INIT_URI_PATTERN =
        Pattern.compile("\\binitialization=\"([^\"]+)\"");

    // ---- hosts / marcadores para detectar el sistema de cada canal ----
    private static final String[] FLOW_MARKERS = {
        "cvattv.com.ar", "cvattv.com.py", "flow.com.ar", "flow.com.py",
        "flow.com.uy", "app.flow.com", "cdn-token.app.flow.com.ar",
    };

    // ---- Estado cacheado del token (volatile en Java; usamos synchronized) ----
    private static String   sCachedHost;
    private static String   sCachedTok;
    private static long     sCachedAt;
    private static long     sCachedTtl;
    private static String[] sRemoteSeeds;
    private static long     sRemoteSeedsAt;
    private static long     sRemoteSeedsTtl;
    private static String[] sRemoteTokens;
    private static long     sRemoteTokensAt;
    private static long     sRemoteTokensTtl;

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
            "1.8.4",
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
            final boolean forceRefresh = request.getFallbackIndex() > 0;
            final String relPath = extractRelativePath(e.url);
            String[] token = getFreshToken(forceRefresh, relPath);
            if (token == null) {
                throw new RuntimeException("MoaiAr: no se obtuvo token Flow CDN");
            }
            url = "https://" + token[0] + "/" + token[1] + "/" + relPath;
            // Headers para la CDN Flow (fiel a hydrateFlowHeaders: distingue PY vs AR
            // y respeta Origin/Referer si el canal ya los define en el catálogo).
            final boolean py = e.url.toLowerCase(Locale.US).contains(".com.py");
            final String flowOrigin = py
                ? "https://portal.app.flow.com.py"
                : "https://portal.app.flow.com.ar";
            if (!hasHeaderIgnoreCase(headers, "Origin")) {
                headers.put("Origin", flowOrigin);
            }
            if (!hasHeaderIgnoreCase(headers, "Referer")) {
                headers.put("Referer", flowOrigin + "/");
            }
        }

        final String format = formatFor(url);

        DrmInfo drm = drmFor(e.drm);

        return new ResolveResult(url, headers, drm, format, 0L);
    }

    private static boolean hasHeaderIgnoreCase(Map<String, String> headers, String name) {
        for (String k : headers.keySet()) {
            if (k != null && k.equalsIgnoreCase(name)) {
                String v = headers.get(k);
                return v != null && !v.trim().isEmpty();
            }
        }
        return false;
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
     * v1.8.3:
     *   - Si forceRefresh es true (fallbackIndex > 0), invalida la caché actual.
     *   - Suma seeds remotos (prueba.json cifrado AES-128-ECB, cache 24 h) como
     *     escalón adicional tras los seeds locales y antes del redirector fijo.
     */
    private static synchronized String[] getFreshToken(boolean forceRefresh, String relPath) {
        final long now = System.currentTimeMillis();
        if (forceRefresh) {
            sCachedHost = null;
            sCachedTok  = null;
            sCachedAt   = 0L;
        }
        if (sCachedHost != null && sCachedTok != null && now - sCachedAt < sCachedTtl) {
            return new String[]{ sCachedHost, sCachedTok };
        }

        final long deadline = now + 18000L;
        final String[][] first = new String[1][];
        final Set<String> triedDns = new HashSet<String>();
        String[] remoteSeeds = null;
        String[] ok;

        // 0) v1.8.4: tokens remotos ya minteados. Funcionan desde cualquier IP
        //    (no estǭn atados a la de origen) y cubren todos los canales, as��
        //    que se prueban antes de pelear con seeds y redirectores.
        ok = validateRemoteTokens(now, deadline, relPath);

        // 1) Camino normal: DNS del CDN con seeds locales + respaldo -hr.
        if (ok == null && System.currentTimeMillis() <= deadline) {
            ok = validateSeeds(FLOW_SEED_URLS, null, triedDns, first, now, deadline);
        }
        if (ok == null && System.currentTimeMillis() <= deadline) {
            ok = validateSeeds(FLOW_FALLBACK_SEED_URLS, null, triedDns, first, now, deadline);
        }
        // 1b) v1.8.3: seeds remotos (prueba.json, cache 24 h) si los locales no validaron.
        if (ok == null && System.currentTimeMillis() <= deadline) {
            remoteSeeds = loadRemoteSeeds(now);
            if (remoteSeeds.length > 0) {
                ok = validateSeeds(remoteSeeds, null, triedDns, first, now, deadline);
            }
        }

        // 2) Respaldo v1.8.2: mismo seed por IP fija de un redirector que no
        //    está bloqueado para esta IP. Solo se usa si el camino normal falló.
        for (int i = 0; ok == null && i < FLOW_REDIRECTOR_IPS.length; i++) {
            if (System.currentTimeMillis() > deadline) break;
            final String ip = FLOW_REDIRECTOR_IPS[i];
            final Set<String> triedPinned = new HashSet<String>();
            ok = validateSeeds(FLOW_SEED_URLS, ip, triedPinned, first, now, deadline);
            if (ok == null && System.currentTimeMillis() <= deadline) {
                ok = validateSeeds(FLOW_FALLBACK_SEED_URLS, ip, triedPinned, first, now, deadline);
            }
            if (ok == null && remoteSeeds != null && remoteSeeds.length > 0
                    && System.currentTimeMillis() <= deadline) {
                ok = validateSeeds(remoteSeeds, ip, triedPinned, first, now, deadline);
            }
        }

        if (ok != null) return ok;

        // 3) Último recurso: primer token aunque la validación haya fallado.
        if (first[0] != null) {
            return cacheToken(first[0][0], first[0][1], now);
        }
        return null;
    }

    /**
     * v1.8.4: descarga el cache remoto de tokens (tokens.txt: host|tok|exp).
     * Cachea 30 min si tiene Ǹxito, 5 min si falla, para no golpear GitHub en
     * cada resolve(). Descarta los que vencen en menos de 5 minutos.
     */
    static synchronized String[] loadRemoteTokens(long now) {
        if (sRemoteTokens != null && now - sRemoteTokensAt < sRemoteTokensTtl) {
            return sRemoteTokens;
        }
        String body = null;
        for (int i = 0; body == null && i < FLOW_TOKENS_URLS.length; i++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(FLOW_TOKENS_URLS[i]).openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", DEFAULT_UA);
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(4000);
                if (conn.getResponseCode() == 200) {
                    body = readText(conn.getInputStream(), 65536);
                }
            } catch (Exception e) {
                System.err.println("[MoaiAr] token mirror " + i + " failed: " + e);
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        try {
            if (body == null) throw new RuntimeException("sin mirror disponible");
            final long minExp = now / 1000L + 300L;
            List<String> list = new ArrayList<String>();
            for (String line : body.split("\n")) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int a = line.indexOf('|');
                int b = a < 0 ? -1 : line.indexOf('|', a + 1);
                if (a <= 0 || b <= 0) continue;
                String host = line.substring(0, a).trim();
                String tok  = line.substring(a + 1, b).trim();
                String exp  = line.substring(b + 1).trim();
                if (host.startsWith("http") || !tok.startsWith("tok_")) continue;
                long expSec;
                try { expSec = Long.parseLong(exp); } catch (Exception ex) { expSec = 0L; }
                if (expSec > 0 && expSec < minExp) continue;
                list.add(host + "|" + tok);
            }
            sRemoteTokens = list.toArray(new String[list.size()]);
            sRemoteTokensAt = now;
            sRemoteTokensTtl = sRemoteTokens.length > 0 ? TOKENS_TTL_MS : TOKENS_FAIL_TTL_MS;
            return sRemoteTokens;
        } catch (Exception e) {
            System.err.println("[MoaiAr] remote tokens failed: " + e);
            sRemoteTokens = new String[0];
            sRemoteTokensAt = now;
            sRemoteTokensTtl = TOKENS_FAIL_TTL_MS;
            return sRemoteTokens;
        }
    }

    /**
     * Prueba los tokens remotos con un MPD + init real. Devuelve el primero que
     * reproduce; null si ninguno sirve para esta red.
     */
    private static String[] validateRemoteTokens(long now, long deadline, String relPath) {
        final String probe = relPath != null && relPath.startsWith("live/")
            ? relPath : FLOW_TOKEN_PROBE_PATH;
        String[] list = loadRemoteTokens(now);
        if (list == null || list.length == 0) return null;
        int tries = 0;
        for (String entry : list) {
            if (tries >= 6 || System.currentTimeMillis() > deadline) break;
            int cut = entry.indexOf('|');
            if (cut <= 0) continue;
            final String host = entry.substring(0, cut);
            final String tok  = entry.substring(cut + 1);
            final String url  = "https://" + host + "/" + tok + "/" + probe;
            tries++;
            if (isTokenMediaPlayable(url)) {
                System.err.println("[MoaiAr] remote token ok " + host);
                return cacheToken(host, tok, now);
            }
        }
        return null;
    }

    /**
     * Descarga y descifra prueba.json (base64 + AES-128-ECB/PKCS5Padding).
     * Cachea 24 h si tiene éxito, o 5 min en caso de error para no penalizar
     * cada resolve() cuando no hay acceso a GitHub.
     */
    static synchronized String[] loadRemoteSeeds(long now) {
        if (sRemoteSeeds != null && now - sRemoteSeedsAt < sRemoteSeedsTtl) {
            return sRemoteSeeds;
        }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(FLOW_REMOTE_SEED_URL).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", DEFAULT_UA);
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(4000);
            if (conn.getResponseCode() != 200) {
                throw new RuntimeException("HTTP " + conn.getResponseCode());
            }
            String b64 = readText(conn.getInputStream(), 32768).trim();
            byte[] encrypted = decodeBase64(b64);
            Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE,
                new SecretKeySpec(FLOW_SEED_AES_KEY.getBytes("UTF-8"), "AES"));
            String plain = new String(cipher.doFinal(encrypted), "UTF-8").trim();

            List<String> urls = new ArrayList<String>();
            Matcher m = JSON_STR_PATTERN.matcher(plain);
            while (m.find()) {
                String u = m.group(1).replace("\\/", "/").trim();
                if (u.startsWith("http://") || u.startsWith("https://")) {
                    urls.add(u);
                }
            }
            sRemoteSeeds = urls.toArray(new String[urls.size()]);
            sRemoteSeedsAt = now;
            sRemoteSeedsTtl = sRemoteSeeds.length > 0 ? SEEDS_TTL_MS : SEEDS_FAIL_TTL_MS;
            return sRemoteSeeds;
        } catch (Exception e) {
            System.err.println("[MoaiAr] remote seeds failed: " + e);
            sRemoteSeeds = new String[0];
            sRemoteSeedsAt = now;
            sRemoteSeedsTtl = SEEDS_FAIL_TTL_MS;
            return sRemoteSeeds;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Decodificador Base64 estándar sin depender de android.util.Base64 ni API 26. */
    private static byte[] decodeBase64(String input) {
        ByteArrayOutputStream out = new ByteArrayOutputStream((input.length() * 3) / 4);
        int accum = 0;
        int bits = 0;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            int v;
            if (c >= 'A' && c <= 'Z') v = c - 'A';
            else if (c >= 'a' && c <= 'z') v = c - 'a' + 26;
            else if (c >= '0' && c <= '9') v = c - '0' + 52;
            else if (c == '+' || c == '-') v = 62;
            else if (c == '/' || c == '_') v = 63;
            else if (c == '=') break;
            else continue;
            accum = (accum << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((accum >> bits) & 0xff);
            }
        }
        return out.toByteArray();
    }

    /**
     * Prueba una lista de seeds (con DNS normal o con IP fija) y devuelve el
     * primero cuyo token permita reproducir un segmento real.
     */
    private static String[] validateSeeds(String[] seeds, String pinnedIp,
                                          Set<String> tried, String[][] first,
                                          long now, long deadline) {
        for (String seedUrl : seeds) {
            if (seedUrl == null || !tried.add(seedUrl)) continue;
            String[] info = pinnedIp == null
                ? probeSeedSafe(seedUrl)
                : probeSeedPinnedSafe(pinnedIp, seedUrl);
            if (info == null) continue;
            if (first[0] == null) first[0] = info;
            if (isTokenMediaPlayable(info[2])) {
                return cacheToken(info[0], info[1], now);
            }
            if (System.currentTimeMillis() > deadline) return null;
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

    /** probeSeedPinned sin excepciones: null si el nodo no entrega token. */
    private static String[] probeSeedPinnedSafe(String ip, String seedUrl) {
        try {
            return probeSeedPinned(ip, seedUrl);
        } catch (Exception e) {
            System.err.println("[MoaiAr] pinned seed failed " + ip + " " + seedUrl + ": " + e);
            return null;
        }
    }

    /**
     * Igual que probeSeed() pero conecta a `ip` conservando SNI y Host del
     * seed. El certificado se valida contra el host del seed.
     */
    private static String[] probeSeedPinned(String ip, String seedUrl) throws Exception {
        URL url = new URL(seedUrl);
        final String host = url.getHost();
        String path = url.getFile();
        if (path == null || path.isEmpty()) path = "/";

        Socket raw = new Socket();
        SSLSocket ssl = null;
        try {
            raw.connect(new InetSocketAddress(ip, 443), 6000);
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            ssl = (SSLSocket) factory.createSocket(raw, host, 443, true);
            ssl.setSoTimeout(8000);
            ssl.startHandshake();

            if (!certificateMatchesHost(host, ssl.getSession())) {
                throw new SSLPeerUnverifiedException("certificado no válido para " + host);
            }

            String request = "GET " + path + " HTTP/1.1" + "\r\n"
                + "Host: " + host + "\r\n"
                + "User-Agent: " + DEFAULT_UA + "\r\n"
                + "Accept: */*" + "\r\n"
                + "Connection: close" + "\r\n\r\n";
            OutputStream out = ssl.getOutputStream();
            out.write(request.getBytes("UTF-8"));
            out.flush();

            InputStream in = ssl.getInputStream();
            String status = readLine(in);
            if (status == null) return null;
            final int code = parseStatusCode(status);
            String location = null;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0 && "Location".equalsIgnoreCase(line.substring(0, colon).trim())) {
                    location = line.substring(colon + 1).trim();
                }
            }
            if (code >= 300 && code <= 308 && location != null && !location.isEmpty()) {
                String[] info = extractTok(location);
                if (info != null) {
                    return new String[]{ info[0], info[1], resolveRelative(seedUrl, location) };
                }
            }
            return null;
        } finally {
            if (ssl != null) { try { ssl.close(); } catch (Exception ignored) { } }
            try { raw.close(); } catch (Exception ignored) { }
        }
    }

    /**
     * Valida el host contra los SAN del certificado. No se usa el
     * HostnameVerifier de javax.net.ssl.HttpsURLConnection: en el JVM de
     * escritorio es un placeholder que siempre devuelve false. La cadena de
     * confianza ya la valida el SSLSocketFactory con el trust store del sistema.
     */
    private static boolean certificateMatchesHost(String host, SSLSession session) {
        try {
            Certificate[] chain = session.getPeerCertificates();
            if (chain == null || chain.length == 0 || !(chain[0] instanceof X509Certificate)) {
                return false;
            }
            Collection<List<?>> sans = ((X509Certificate) chain[0]).getSubjectAlternativeNames();
            if (sans == null) return false;
            for (List<?> san : sans) {
                Object type = san.get(0);
                Object value = san.get(1);
                if (type instanceof Integer && ((Integer) type).intValue() == 2
                        && value != null && matchesHost(host, value.toString())) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean matchesHost(String host, String pattern) {
        if (host == null || pattern == null) return false;
        final String h = host.toLowerCase(Locale.US);
        final String p = pattern.toLowerCase(Locale.US);
        if (p.startsWith("*.")) {
            String suffix = p.substring(1); // ".cvattv.com.ar"
            if (!h.endsWith(suffix)) return false;
            String label = h.substring(0, h.length() - suffix.length());
            return label.length() > 0 && label.indexOf('.') < 0;
        }
        return h.equals(p);
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') buf.write(c);
        }
        if (c == -1 && buf.size() == 0) return null;
        return buf.toString("ISO-8859-1");
    }

    private static int parseStatusCode(String statusLine) {
        String[] parts = statusLine.trim().split("\\s+");
        if (parts.length >= 2) {
            try { return Integer.parseInt(parts[1]); } catch (Exception ignored) { }
        }
        return 0;
    }

    /**
     * v1.8.2: un MPD 2xx NO alcanza (el CDN sirve el manifest sin validar el
     * token). Se exige además que el init segment del manifest responda 200 y
     * sea un MP4 real (ftyp). Así se evita cachear un token que no reproduce.
     */
    private static boolean isTokenMediaPlayable(String finalUrl) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(finalUrl).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", DEFAULT_UA);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(6000);
            if (conn.getResponseCode() != 200) return false;

            String mpd = readText(conn.getInputStream(), 262144);
            // Descarta páginas HTML/errores que igual devuelven 200.
            if (mpd.indexOf("<MPD") < 0) return false;

            Matcher rep = REP_ID_PATTERN.matcher(mpd);
            Matcher ini = INIT_URI_PATTERN.matcher(mpd);
            // Manifests atípicos (sin Representation/init): alcanza el 200.
            if (!rep.find() || !ini.find()) return true;

            String initName = ini.group(1).replace("$RepresentationID$", rep.group(1));
            // Base real: si el MPD redirigió (qwilt), los segmentos viven en el
            // host final, no en el que entregó el token.
            String base = normalizeUrl(conn.getURL().toString());
            int cut = base.indexOf('?');
            if (cut >= 0) base = base.substring(0, cut);
            cut = base.indexOf('#');
            if (cut >= 0) base = base.substring(0, cut);
            cut = base.lastIndexOf('/');
            String segUrl = (cut >= 0 ? base.substring(0, cut + 1) : base) + initName;

            return probeSegmentState(segUrl) != 0;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Pide un init segment y verifica que sea MP4 (caja ftyp).
     * Devuelve 1 = OK, 0 = rechazado, -1 = no verificable desde este cliente.
     *
     * Google Edge Cache bloquea por fingerprint TLS al JVM de escritorio con
     * "blocked_client" (Python/curl/Android sí pasan). Ese caso no debe
     * descartar un token que el MPD ya validó: en Android el fetch real lo
     * hace Conscrypt/ExoPlayer, no el JVM de escritorio.
     */
    private static int probeSegmentState(String segUrl) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(segUrl).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", DEFAULT_UA);
            conn.setRequestProperty("Origin", "https://portal.app.flow.com.ar");
            conn.setRequestProperty("Referer", "https://portal.app.flow.com.ar/");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(6000);
            int code = conn.getResponseCode();
            if (code == 200) {
                InputStream in = conn.getInputStream();
                byte[] head = new byte[8];
                int n = 0;
                while (n < head.length) {
                    int r = in.read(head, n, head.length - n);
                    if (r < 0) break;
                    n += r;
                }
                return (n == 8 && head[4] == 'f' && head[5] == 't' && head[6] == 'y' && head[7] == 'p') ? 1 : 0;
            }

            String proxyStatus = conn.getHeaderField("proxy-status");
            if (proxyStatus != null && proxyStatus.indexOf("blocked_client") >= 0) return -1;
            String server = conn.getHeaderField("server");
            if (server != null && server.indexOf("Google-Edge-Cache") >= 0) {
                String body = "";
                try { body = readText(conn.getErrorStream(), 400); } catch (Exception ignored) { }
                if (body.indexOf("blocked_client") >= 0) return -1;
            }
            // Qwilt también rechaza el fingerprint TLS del JVM de escritorio
            // (401) aunque el token sea válido; el MPD ya respondió 200.
            if (code == 401 && server != null && server.indexOf("Qwilt") >= 0) return -1;
            return 0;
        } catch (Exception e) {
            return 0;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readText(InputStream in, int max) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while (out.size() < max && (n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toString("UTF-8");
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
            return normalizeUrl(relative);
        }
        try {
            return normalizeUrl(new URL(new URL(baseUrl), relative).toString());
        } catch (Exception e) {
            return relative;
        }
    }

    /**
     * Quita el puerto 443 explícito que agrega el CDN en sus Location
     * ("https://host:443/..."). Qwilt rechaza el Host con puerto; el reproductor
     * ya arma las URLs sin puerto, así que la validación debe usar el mismo
     * formato que después usa ExoPlayer.
     */
    private static String normalizeUrl(String url) {
        if (url == null) return null;
        return url.replaceFirst("^(https?://[^/]+):443(?=/|$)", "$1");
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