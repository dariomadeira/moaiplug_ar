# 🔍 Diagnóstico: canales Flow con HTTP 403 en `moaiplug_ar`

> **Fecha del incidente:** 2 de diciembre de 2026
> **Plugin:** `moaiplug_ar` v1.8.0 (commit `1596a26`)
> **App:** `moai3` (contrato v1)
> **Red afectada:** Starlink Argentina — IP pública `153.67.7.28` (AS14593)
> **Estado:** causa raíz identificada. **v1.8.1** (validación + seeds `-hr`) quedó obsoleta por un segundo bloqueo; el fix vigente es **v1.8.2** (validación MPD+segmento y redirector por IP fija). Ver §12.

---

## 1. Resumen ejecutivo

El plugin **no estaba roto a nivel de instalación, manifest, dex ni contrato**. El problema era de **resolución de tokens del CDN de Flow**:

- Todos los canales Flow del catálogo (`cvattv` / `flow.com.ar`) devolvían **HTTP 403**.
- La causa es que el plugin obtiene **un único token** desde el seed `chromecast.cvattv.com.ar/.../Viajar...`.
- Ese seed es redirigido a un edge **`edge-liveNN-sl`**, que rechaza esta IP con **403** de forma determinística.
- Los edges **`edge-liveNN-hr`** sí responden **200** para los mismos canales.
- Reutilizando un token de un edge `-hr`, **233/233 canales Flow del catálogo devolvieron 200 con MPD DASH válido**.

El artículo oficial de soporte de Starlink documenta el mismo escenario: Flow bloquea direcciones IP puntuales de Starlink y recomienda pedir la inclusión en whitelist:

<https://starlink.com/support/article/a2f32db1-308f-8971-0f19-ec3e48d273ce>

---

## 2. Síntoma

- La app abre el catálogo, pero los canales principales de Argentina (Telefe, El Trece, América, TN, C5N, ESPN, HBO, etc.) no reproducen.
- El plugin “parecía muerto”, aunque seguía instalado y actualizado.
- Los canales **no-Flow** (HLS directos, radios, señales provinciales) seguían funcionando en su mayoría.

---

## 3. Qué se descartó primero

| Hipótesis | Verificación | Resultado |
|---|---|---|
| Instalación / actualización rota | `plugin.dex` local, `manifest.json` local y remoto (`main`) | ✅ Coinciden |
| SHA-256 incorrecto | `1c2d6f2270ff8a2bf331f136a3a91cbafbc775348d107d7aeb8ad2f9efce1194` | ✅ Coincide con el manifest |
| Contrato incompatible | `minContrato/maxContrato = 1` vs `CURRENT_CONTRACT = 1` | ✅ Compatible |
| Clases/campos del contrato | `PluginChannel` con 6 campos (`flag` con default) | ✅ Compatible |
| Timeout de resolución (20 s) | Resolución local sin demoras anómalas | ✅ No aplica |

Conclusión parcial: **el problema era funcional (streams), no de empaquetado**.

---

## 4. Auditoría del catálogo

Herramienta: `tools/check_channels.py`

```powershell
$env:PYTHONIOENCODING='utf-8'
py -3 tools/check_channels.py --workers 24 --timeout 8 --output "$env:TEMP\ar_check.json" --failed-only
```

Resultado sobre **501 canales**:

| Grupo | OK | FAIL | Total |
|---|---:|---:|---:|
| Flow / cvattv | **0** | **233** | **233** |
| No-Flow | 231 | 37 | 268 |
| **Total** | **231** | **270** | **501** |

Dato clave: **el 100 % de los canales Flow fallaba**, mientras que el 86 % de los no-Flow funcionaba. Eso descartó un problema general de red y apuntó directo al CDN de Flow.

---

## 5. Evidencia técnica del fallo Flow

### 5.1 El seed responde y entrega token

```
GET https://chromecast.cvattv.com.ar/live/c6eds/Viajar/SA_Live_dash_cenc/Viajar.mpd
→ 302 Found
Location: https://edge-live20-sl.cvattv.com.ar:443/tok_<JWT>/live/c6eds/Viajar/SA_Live_dash_enc/Viajar.mpd
Server: NEA-CDN-SW
X-IP-Tos: 192
```

El JWT incluye:

- `sip`: `153.67.7.28` (IP del cliente, correcta)
- `exp`: vigente
- `path`: ruta correcta
- `session_id`, `client_id`, `device_id`: vacíos
- `session_cdn_id`: presente

### 5.2 La URL con token devuelve 403

```
GET https://edge-live20-sl.cvattv.com.ar:443/tok_<JWT>/live/c6eds/Viajar/SA_Live_dash_enc/Viajar.mpd
→ 403 Forbidden
Server: NEA-CDN-SW
X-IP-Tos: 0
Content-Type: text/html; charset=utf-8
```

El cuerpo es una página XHTML genérica de error, sin detalle adicional. Se probó en Python, `curl.exe` y el navegador real (Chrome), siempre con el mismo resultado.

### 5.3 Pruebas alternativas descartadas

| Prueba | Resultado |
|---|---|
| `?cdntoken=`, `?token=`, `?tok=` en el edge | 403 |
| `Authorization: Bearer <tok>` / `X-Flow-Token` | 401 |
| `x-flow-origin` con distintos valores | 403 |
| `cdn-token.app.flow.com.ar/cdntoken/v2/generator?path=...` | 401 `{"message":"Unauthorized"}` |
| `cdn-flow-balancer.app.flow.com.ar/...?token=...` | 401 `{"error":"Invalid or expired token"}` |
| Mismo path, token fresco, mismo edge | 403 |
| Acceso IPv6 | El edge no resuelve por IPv6 |

---

## 6. Causa raíz

### 6.1 Los edges `-sl` rechazan esta IP; los `-hr` no

Se probaron seeds de todas las familias (`c3eds`, `c4eds`, `c6eds`, `c7eds`) y el comportamiento es determinístico:

| Canal | Edge asignado | Resultado |
|---|---|---|
| `Viajar` | `edge-live20-sl` | **403** (12/12 intentos) |
| `America24` | `edge-live20-sl` | **403** (8/8) |
| `AmericaTV` | `edge-live01-sl` | **403** (8/8) |
| `C5N` | `edge-live18-hr` | **200** |
| `ESPNHD` | `edge-live18-hr` | **200** |
| `TelefeHD` | `edge-liveNN-hr` | **200** |
| `HBOHD` | `edge-liveNN-hr` | **200** |

Reintentar el mismo seed **no cambia** el edge asignado: el balanceador mantiene el mapeo canal → edge.

### 6.2 Un token de un edge `-hr` sirve para todos los canales

Con un token obtenido desde `c7eds/C5N` (`edge-live18-hr`), se probaron los paths de todo el catálogo:

| Resultado | Canales |
|---|---:|
| HTTP 200 con MPD DASH | **233 / 233** |
| 403 / 503 | 0 |

Verificación de contenido en TelefeHD, C5N, AmericaTV, TodoNoticias, ESPNHD y HBOHD:

```
Content-Type: application/dash+xml
<MPD ...>
... cenc ...
```

Es decir: los streams están sanos; **el único problema es el edge desde el que se pide el token**.

### 6.3 Por qué el plugin falla para *todos* los canales

`MoaiArPlugin.getFreshToken()` toma el primer seed de `FLOW_SEED_URLS`:

```java
private static final String[] FLOW_SEED_URLS = {
    "https://chromecast.cvattv.com.ar/live/c6eds/Viajar/SA_Live_dash_cenc/Viajar.mpd",
    "https://cdn-py.cvattv.com.ar/live/c6eds/EWTN/SA_Live_dash_enc/EWTN.mpd",
    "https://cdn-py.cvattv.com.ar/live/c4eds/UNICANAL_C4/SA_Live_dash_enc/UNICANAL_C4.mpd",
    "https://cdn-py.cvattv.com.ar/live/c4eds/TELEFUTURO_C4/SA_Live_dash_enc/TELEFUTURO_C4.mpd",
};
```

`probeSeed()` extrae `host` + `tok_` del `Location` del 302 **sin validar la respuesta final**. Ese token de `edge-live20-sl` se cachea 45–60 s y se reutiliza para **todos** los canales Flow:

```java
String url = e.url;
if (isFlow(e.url)) {
    String[] token = getFreshToken();          // token del seed -sl
    String relPath = extractRelativePath(e.url);
    url = "https://" + token[0] + "/" + token[1] + "/" + relPath;
    // ...
}
```

Resultado: un token de un pool bloqueado se aplica a todos los canales → 403 masivo.

### 6.4 Relación con Starlink

El soporte oficial de Starlink lo describe explícitamente:

> “FLOW está bloqueando algunas direcciones IP de Starlink… FLOW revisa o incluye en la lista blanca direcciones IP individuales, no redes enteras… Debido a que las IP de Starlink pueden cambiar, pueden producirse problemas de acceso de forma intermitente.”

Los edges `-sl` serían el pool afectado por ese bloqueo; los `-hr` no. Esto también explica por qué el problema **aparece y desaparece** según la IP/edge asignado.

---

## 7. Fix aplicado (v1.8.1)

### 7.1 Cambios en `MoaiArPlugin.java`

1. **Agregar seeds que hoy caen en `-hr`** (además de los existentes):

```java
private static final String[] FLOW_SEED_URLS = {
    // Seeds validados en edges -hr (funcionan desde Starlink):
    "https://cdn.cvattv.com.ar/live/c7eds/C5N/SA_Live_dash_cenc/C5N.mpd",
    "https://cdn.cvattv.com.ar/live/c3eds/ESPNHD/SA_Live_dash_cenc/ESPNHD.mpd",
    "https://cdn.cvattv.com.ar/live/c6eds/Canal_90/SA_Live_dash_cenc/Canal_90.mpd",
    // Fallbacks históricos:
    "https://chromecast.cvattv.com.ar/live/c6eds/Viajar/SA_Live_dash_cenc/Viajar.mpd",
    "https://cdn-py.cvattv.com.ar/live/c6eds/EWTN/SA_Live_dash_enc/EWTN.mpd",
    // ...
};
```

2. **Validar el token antes de cachearlo.** Después de `probeSeed()`, pedir la URL final y exigir `2xx`:

```java
String[] info = probeSeed(seedUrl);
if (info != null && isValidToken(info[0], info[1], seedUrl)) {
    sCachedHost = info[0];
    sCachedTok  = info[1];
    // ...
    return info;
}
```

`isValidToken()` debe:

- Construir la URL final con el path del propio seed.
- Hacer `GET` con `User-Agent` (sin `Origin`/`Referer`).
- Aceptar solo `200..299`.
- Devolver `false` ante `403`, `503` o timeout, para pasar al siguiente seed.

3. **Mantener el fallback actual** si ningún seed valida (no romper redes donde el bloqueo no exista).

> Nota: el seed **no debe llevar** `Origin` ni `Referer`; con esos headers el propio seed devuelve 403. El plugin hoy solo manda `User-Agent`, así que está correcto.

### 7.2 Cambios en `tools/check_channels.py`

Replicar la misma lógica: validar el token del seed y, si el edge devuelve 403/503, reintentar con otro seed antes de marcar el canal como caído. Así la auditoría refleja la realidad reproducible.

### 7.3 Alternativa de contingencia

Si se confirma que el problema es 100 % bloqueo de IP por parte de Flow:

- Pedir a Flow la revisión/whitelist de la IP Starlink actual (canales de soporte oficiales).
- Mientras tanto, el fallback a edges `-hr` permite seguir operando sin changes de catálogo.

---

## 8. Cómo verificar el estado actual

### 8.1 Chequeo rápido de seed y edge

```powershell
$env:PYTHONIOENCODING='utf-8'
py -3 -c @"
import urllib.request, urllib.error
class NR(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*a,**k): return None
def g(u,h):
    try:
        r=urllib.request.build_opener(NR).open(urllib.request.Request(u,headers=h),timeout=15)
        return r.status, r.headers.get('Location')
    except urllib.error.HTTPError as e:
        return e.code, e.headers.get('Location')
UA={'User-Agent':'Mozilla/5.0'}
seed='https://chromecast.cvattv.com.ar/live/c6eds/Viajar/SA_Live_dash_cenc/Viajar.mpd'
c,loc=g(seed,UA)
print('seed:', c)
print('edge:', loc.split('/')[2] if loc else None)
if loc:
    h={**UA,'Origin':'https://portal.app.flow.com.ar','Referer':'https://portal.app.flow.com.ar/'}
    print('final:', g(loc,h)[0])
"@
```

Interpretación:

- `final: 200` → el edge asignado está operativo.
- `final: 403` → edge bloqueado; el plugin necesita el fix de validación/fallback.
- `final: 503` → el path no existe en ese edge (revisar nombre/ruta).

### 8.2 Auditoría completa

```powershell
$env:PYTHONIOENCODING='utf-8'
py -3 tools/check_channels.py --workers 24 --timeout 8 --output "$env:TEMP\ar_check.json" --failed-only
```

---

## 9. Estado al cierre

- **Reporte del usuario:** los canales volvieron a funcionar normalmente sin cambios en el plugin.
- **Verificación desde esta PC al momento de documentar:**
  - Seed `Viajar` → `edge-live20-sl` → **403** (sigue bloqueado desde esta conexión).
  - Seed `C5N` → `edge-live18-hr` → **200** con `application/dash+xml`.
- **Interpretación:** el dispositivo puede haber quedado asignado a un edge `-hr` o la IP pública cambió. El problema es **intermitente por diseño** (bloqueo por IP/edge), por lo que puede reaparecer.
- **Recaída:** el 2 de diciembre de 2026 el usuario volvió a reportar todos los canales Flow caídos. El chequeo rápido confirmó el mismo patrón: seed `Viajar` → `edge-live20-sl` → **403**, y el mismo canal con token `-hr` → **200**.
- **Resolución:** se implementó el fix de validación + fallback y se publicó como **v1.8.1**. Ver §11.
- **Contingencia pendiente:** si el bloqueo alcanza también al pool `-hr`, el único camino restante es pedir a Flow la revisión/whitelist de la IP.

---

## 12. Segundo incidente: el CDN AR también bloqueó el camino de respaldo (fix v1.8.2)

Al poco tiempo de publicar v1.8.1, los 233 canales Flow volvieron a fallar. El
fallback a `-hr` ya no alcanzaba: los seeds de respaldo (`cdn.cvattv.com.ar`)
también devolvían **403** desde esta IP.

### 12.1 Lo que se observó

| Prueba | Resultado |
|---|---|
| `chromecast.cvattv.com.ar` (seed histórico) | 403, sin `Location` |
| `cdn-py.cvattv.com.ar` (Paraguay) | 302 a `edgeNN-cde-py.cvattv.com.ar` |
| MPD/segmentos en `edgeNN-cde-py` | **403** siempre (`Error 403 Forbidden`) |
| `cdn.cvattv.com.ar` por DNS (`181.12.36.150`) | 403 |
| Barrido `181.12.36-37.x` | ningún nodo con 302; sólo MPD 200 o 403 |
| Barrido `201.235.66.x` | `201.235.66.114` devuelve **302 con token válido** |
| Token de `.114` → `flow-cdn-gcp.app.flow.com.ar` | MPD 200 + init `.mp4` 200 (`ftyp`) |
| Token de `.114` → `flow-live-t...qwilted` | MPD 302 → nodo `qn-...`; init 200 |
| Mismo token desde el JVM de escritorio | `403 blocked_client` (Google Edge Cache) / `401` (Qwilt) |
| Mismo token desde Python/curl/Android | 200 |

La conclusión es que el bloqueo ya no es sólo del pool `-sl`: el vhost AR por
DNS entrega 403, y el pool PY (`-cde-py`) también rechaza los segmentos. El
único camino que sigue entregando tokens válidos es el **redirector por IP fija**
`201.235.66.114`, que responde con el `302` y deriva a `flow-cdn-gcp` o a Qwilt.

Además, el JVM de escritorio recibe `blocked_client` de Google Edge Cache por
fingerprint TLS. Ese bloqueo **no** aplica a Python/curl ni al stack de Android
(Conscrypt/ExoPlayer), que es el que finalmente reproduce el stream. Por eso la
validación del plugin no puede descartar un token sólo porque el segmento falle
en la JVM de escritorio.

### 12.2 Fix implementado (v1.8.2)

En `MoaiArPlugin.java`:

1. **Validación real**: el MPD debe ser 200 y contener `<MPD`; si el manifest
   trae `Representation`/`initialization`, se pide el init segment y se exige
   `ftyp` (MP4 real). Un 200 de una página HTML ya no cuenta.
2. **Fallback por IP fija**: si el camino normal (DNS) y los seeds `-hr` fallan,
   se repiten los mismos seeds conectando a `201.235.66.114` con SNI/Host del
   seed y validación de certificado por SAN (`*.cvattv.com.ar`).
3. **Redirects del MPD**: si el token cae en Qwilt, el manifest redirige a un
   nodo `qn-...`; la validación usa la URL final (`conn.getURL()`) como base de
   los segmentos, no la URL anterior al redirect.
4. **Normalización de `:443`**: el CDN agrega el puerto explícito en sus
   `Location`; Qwilt rechaza ese `Host`. Las URLs se normalizan antes de validar.
5. **Bloqueos de fingerprint**: `blocked_client` de Google Edge Cache y `401`
   de Qwilt se tratan como "no verificable" (`-1`), no como token inválido. El
   MPD ya probó que el token sirve; en Android el fetch real lo hace ExoPlayer.
6. **Orden**: camino normal primero; el redirector por IP fija sólo se usa si
   el camino normal no produce un token reproducible.
7. `tools/check_channels.py` espeja la misma lógica (normal → IP fija,
   MPD + init, normalización de puerto).

### 12.3 Verificación del build v1.8.2

| Métrica | Resultado |
|---|---|
| Canales resueltos | 501 / 501 |
| Canales Flow sobre `flow-cdn-gcp.app.flow.com.ar` | 233 |
| Tiempo del autotest | ~3,9 s |
| MPD 200 + init `.mp4` 200 en los 233 canales Flow (Python) | 233 / 233, 0 fallas |
| `check_channels.py --search telefe` | 3 / 3 OK |
| Token elegido en esta red | `flow-cdn-gcp.app.flow.com.ar` (~2,3 s) |

> El camino normal sigue intacto: en una red donde `chromecast.cvattv.com.ar` o
> `cdn.cvattv.com.ar` respondan 302 con un token reproducible, el plugin usa ese
> token y nunca toca la IP fija.

### 12.4 Limitación conocida

El redirector `201.235.66.114` es una IP fija de la red de Flow. Si Flow la
retira o la bloquea, el fallback deja de funcionar y habrá que buscar otro nodo
(barrido de `201.235.66.0/24` o de la red AR). El camino normal y los seeds
históricos se mantienen como primera opción para no depender de esa IP.

---

## 13. Anexo: archivos y datos relevantes

| Archivo | Rol |
|---|---|
| `src/plugin/java/com/infomak/moai/ar/MoaiArPlugin.java` | `isFlow`, `getFreshToken`, `probeSeed`, `extractRelativePath`, `formatFor`, `drmFor` |
| `src/plugin/java/com/infomak/moai/ar/MoaiCatalog.java` | Catálogo generado; 233 entradas Flow con URLs `cdn-token.app.flow.com.ar` / `cdn-flow-balancer` |
| `tools/check_channels.py` | Auditoría de canales; espeja la lógica Flow del plugin |
| `tools/generate_catalog.py` | Generación del catálogo desde `master.json` |
| `manifest.json` | v1.8.2; SHA-256 del dex |
| `docs/moai-ar-spec.md` | Especificación del plugin (G1–G4) |

Datos del incidente:

- IP pública: `153.67.7.28` — `customer.bnssarg1.isp.starlink.com` (AS14593, Buenos Aires).
- Edge bloqueado observado: `edge-live20-sl.cvattv.com.ar`.
- Edge operativo observado: `edge-live18-hr.cvattv.com.ar`.
- Resultado con token `-hr`: **233/233 canales Flow = HTTP 200**.
- Resultado con token `-sl`: **233/233 canales Flow = HTTP 403**.

## 11. Fix implementado (v1.8.1)

Implementado en `src/plugin/java/com/infomak/moai/ar/MoaiArPlugin.java`:

1. `FLOW_SEED_URLS` se mantiene igual: el camino normal sigue siendo el mismo de siempre.
2. Se agrega `FLOW_FALLBACK_SEED_URLS` con seeds que caen en el pool `-hr`:
   `c7eds/C5N`, `c3eds/ESPNHD`, `c6eds/Canal_90`.
3. `probeSeed()` ahora devuelve `[host, tok, urlFinal]`.
4. `getFreshToken()` valida cada candidato con `isTokenPlayable()` (GET a la URL
   final, acepta solo `200..299`) antes de cachearlo:
   - primero prueba los seeds históricos;
   - si ninguno valida, prueba los seeds de respaldo `-hr`;
   - si **ninguno** valida, usa el primer token obtenido (comportamiento
     anterior) para no romper redes con fallas transitorias.
5. El token validado se cachea 45–60 s como antes, así que la validación se paga
   una sola vez por refresco, no por canal.
6. `tools/check_channels.py` replica la misma lógica, para que la auditoría
   refleje exactamente lo que hace el plugin.

### Verificación del build v1.8.1

Autotest en JVM (`java -cp build/plugin;build/contract com.infomak.moai.ar.MoaiArPlugin`):

| Métrica | Resultado |
|---|---|
| Canales resueltos | 501 / 501 |
| Resoluciones nulas | 0 |
| Canales Flow sobre edge `-hr` | 233 |
| Canales Flow sobre edge `-sl` | 0 |
| Tiempo total del autotest | ~2,3 s |

Verificación HTTP de una muestra de las URLs resueltas (TelefeHD, ArtearHD,
AmericaTV, Canal 90, TodoNoticias, C5N, ESPNHD, HBOHD): **8/8 = 200
`application/dash+xml` con `<MPD`**. Auditoría con `check_channels.py
--search telefe`: 3/3 OK, token inicial obtenido de `edge-live18-hr`.

> En redes donde el pool `-sl` funciona normalmente, la validación da 200 en el
> primer seed y el comportamiento es idéntico al de v1.8.0.
---

*Documento generado el 2 de diciembre de 2026.*
---

## v1.8.4: el token no está atado a la IP

La causa raíz del 403 no era el token sino el **redirector**: cada IP solo puede
pedir token a algunos nodos (`X-IP-Tos`). Pero un token ya minteado sirve desde
cualquier red:

- 5 tokens pedidos desde 5 IPs argentinas distintas (proxies) → MPD + init
  (`ftyp`) OK desde Starlink AR, con `sip` distinto a la IP del que reproduce.
- Un solo token reprodujo **230/230** canales Flow del catálogo (el `path` del
  JWT no se valida).
- GitHub Actions (Azure, US) no puede hablar con los redirectores ni reproducir
  el CDN, pero sí puede mintear a través de proxies argentinos: ~11 tokens por
  corrida.

Por eso v1.8.4 consume un caché público de tokens refrescado cada 6 h
(`dariomadeira/moai-flow-tokens`), los valida contra el canal que se abre y
recién después cae a seeds/redirector fijo. Ver
[`tokens_flow_compartidos.md`](tokens_flow_compartidos.md).

---
