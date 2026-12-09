# Tokens Flow compartidos (v1.8.4)

## Hallazgo

El token que entrega el redirector de Flow **no está atado a la IP** que lo pidió.

Prueba (diciembre 2026): se mintieron tokens desde 5 IPs argentinas distintas
(proxies), y todos reprodujeron MPD + segmento de inicialización (`ftyp`) desde
otra red (Starlink AR) — con `sip` en el payload distinto a la IP del que
reproducía. Además, **un mismo token sirve para los 230 canales Flow** del
catálogo: el `path` del JWT no se valida (Telefe → C5N, ESPN, Unicanal, etc.).

Consecuencia: si alguien con acceso a un redirector mintea el token, **cualquier
usuario lo puede usar**, sin importar su red ni su IP.

## Qué se hizo

Repo público `dariomadeira/moai-flow-tokens`:

- `tools/mint.py`: pide el seed de Flow a `201.235.66.{114,122,115,123}` a través
  de proxies argentinos (listas públicas), extrae `tok_` del 302 y guarda
  `host|tok|exp`.
- `.github/workflows/refresh.yml`: corre cada 3 h en GitHub Actions y commitea
  `tokens.txt` + `tokens.json`. (Se pide cada 3 h, no cada 6, porque GitHub
  retrasa/saltea los cron en repos poco activos; así caen suficientes runs.)
- `tokens.txt`: lo que consume el plugin (una línea por token, comentarios con `#`).

El runner de GitHub no está en Argentina y **no puede** hablar con los
redirectores ni reproducir el CDN (403 geográfico), pero sí puede usar los proxies
argentinos para mintear: una corrida típica junta ~11 tokens en ~80 s.

## Cómo lo usa el plugin

`MoaiArPlugin.getFreshToken()`:

1. `loadRemoteTokens()` baja `tokens.txt` (3 mirrors: raw `main`, jsDelivr y
   raw `refs/heads/main`), descarta los que vencen en < 5 min y cachea 30 min
   (5 min si falla).
2. `validateRemoteTokens()` prueba hasta 6 tokens contra el MPD + init del
   **canal que se está abriendo** y usa el primero que reproduce.
3. Si ninguno sirve, sigue el camino viejo: seeds locales → seeds remotas
   (`prueba.json`) → redirector fijo por IP → primer token aunque no valide.

Así un usuario en una red donde `201.235.66.114` responde 403 igual reproduce,
porque el token lo minteó otra IP. Los tokens duran 48 h y el refresh corre cada
3 h, así que hay amplio margen de refrescos.

## Mantenimiento

- Repo: https://github.com/dariomadeira/moai-flow-tokens
- Forzar refresh: `gh workflow run refresh.yml --repo dariomadeira/moai-flow-tokens`
- Revisar salud: `gh run list --repo dariomadeira/moai-flow-tokens --limit 5`
- Si el formato cambia, actualizar `loadRemoteTokens()` en el plugin.

## Monitoreo y salud

El repo `moai-flow-tokens` tiene un chequeo diario (`health.yml`) que falla si
hay 0 tokens, si al mejor le quedan menos de 12 h o si no se refrescó en 26 h.
Cuando eso pasa:

1. dispara `refresh.yml` de inmediato, y
2. abre/actualiza el issue **"Tokens Flow: refresh caido o por vencer"**
   asignado a `dariomadeira` (llega por mail).

Cuando vuelve a haber tokens sanos, el mismo workflow comenta y cierra el issue.

### Runbook corto

| Síntoma | Acción |
|---|---|
| Issue "Tokens Flow..." | revisar `gh run list --repo dariomadeira/moai-flow-tokens`; si hace falta, `gh workflow run refresh.yml` |
| 0 tokens en una corrida | reintentar: cada corrida usa listas de proxies distintas |
| Plugin dice "SHA-256 mismatch" | se actualizó dentro de los 5 min del push; reintentar |
| Flow anda en unos equipos y no en otros | plugin < 1.8.4 |

### Dónde está todo

- Método completo (arquitectura, generación, mantenimiento, seguridad):
  [`moai-flow-tokens/docs/METODO.md`](https://github.com/dariomadeira/moai-flow-tokens/blob/main/docs/METODO.md)
- Caché vivo: <https://raw.githubusercontent.com/dariomadeira/moai-flow-tokens/main/tokens.txt>
