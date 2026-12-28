# Fichero Studio — Android shell

The WebView shell that turns the studio (this repo's `src/`, built by Vite) into an app:
`com.lj.ficherostudio`, min SDK 26, target 36.

## Files

- `app/src/main/java/com/lj/ficherostudio/MainActivity.kt` — WebView host; probes
  `http://127.0.0.1:3000/` (the Node studio server) and falls back to the bundled
  `assets/www/index.html` (`file://`) when it is not reachable.
- `ApiProxy.kt` — proxies `/api/*` to the Node server (only used on the http origin).
- `LocalStudioApi.kt` — in-process `/api/*` stand-in used when running from `file://`
  (see "Offline API" below). Registered as the JS bridge `FicheroHost`.
- `BleBridge.kt` — native Bluetooth LE bridge exposed as `AndroidBle`
  (ff01 notify / ff02 write / ff03 credit+MTU, the FICHERO 6181 protocol).
- `Permissions.kt` — runtime BLUETOOTH_SCAN / BLUETOOTH_CONNECT request.
- `ServerConfig.kt` — persisted studio server URL.
- `MdnsAdvertiser.kt` — mDNS advert of the local server (reconstructed from bytecode,
  not byte-identical to the original).
- `app/src/main/AndroidManifest.xml` — permissions (INTERNET, BLUETOOTH*, cleartext),
  single `MainActivity`.
- `app/src/main/assets/www/assets/fichero-local-api.js` — the `window.fetch` shim for the
  offline API (copy alongside the Vite build in `assets/www/`).

## Offline API (image import fix)

When the app runs from the bundled assets (no Node server), every relative `/api/*` call in
the studio bundle would 404 — that is what broke image import ("Image upload failed").

- `fichero-local-api.js` (loaded from `index.html` before the app module) patches
  `window.fetch` for `/api/...` when `location.protocol === 'file:'` and `window.FicheroHost`
  exists, and routes to `LocalStudioApi` (saveAsset / listAssets / gcAssets / loadScene /
  saveScene / preview / readAssetDataUrl).
- `shouldInterceptRequest` serves `GET /api/assets/images|fonts/<file>` from
  `filesDir/fichero-assets/` so `<img src>` and `FontFace` can load the files.
- Storage: `filesDir/fichero-assets/{images,fonts}/<sha256>.<ext>`, `meta.json`, `scene.json`
  (same shapes as the Node server in `server.ts`).

NB `shouldInterceptRequest` runs on a WebView background thread: do not call any WebView
method there (`view.url` throws `WebView.checkThread`). The origin gate uses the
`@Volatile isFileOrigin` flag maintained on the UI thread instead.

## Build (no Gradle)

The phone build used a hand-rolled toolchain: JDK 17, kotlinc 2.2.20, the platform-36
`android.jar`, build-tools r36 (d8 + apksigner) and the androidx AARs on the classpath.

    kotlinc -cp android.jar:<androidx jars> -d out \
        app/src/main/java/com/lj/ficherostudio/*.kt
    d8 --min-api 26 --lib android.jar --output . <out/**/*.class>   # -> classes.dex

Then build the frontend and repack the AGP-built base APK:

    (cd .. && npx vite build --base ./)     # --base ./ is required: file:// origin
    python3 tools/apk/repack_fichero.py <base.apk> <www-dir> classes.dex out.apk \
        .signing/key.pem .signing/cert.der

`<www-dir>` = the Vite `dist/` + `fichero-local-api.js` + `index.html` carrying
`<script src="./assets/fichero-local-api.js"></script>` before the module script.
`repack_fichero.py`'s `__main__` only forwards 4 argv — call `main(base, www, dex, out, key,
cert)` from Python to pass the key/cert.

The signing key is NOT in this repo (`CN=Fichero Studio`, RSA-2048). An APK signed with a
new key installs as a fresh app, not an update.

## Bundled assets (`src/main/assets/www/`)

The shipped APK serves the **Dec-26 final compiled frontend** from `assets/www/`:
`index-Cfpt6vHE.js` (963,037 B) + `index-Y0Cvq_Pb.css` (44,550 B). Those are the real
final build (the `fs-*` toolbar redesign). They are **not** the source in `src/` — the
source tree is the older editable state, and the final App.tsx/index.css source was never
recovered. See `src/main/assets/www/README.md`.

So: `npx vite build` from `src/` gives the *older* UI. To ship the final UI, use the
bundled assets as-is (that is what the released APK does).
