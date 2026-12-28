# Bundled frontend assets (the **Dec-26 final** build)

These files are the **compiled** studio frontend that the shipped APK serves from
`assets/www/`. They are the real Dec-26 final build — byte-identical to the bundle
extracted from the original APK (sha256:

    index-Cfpt6vHE.js    9137fa5ee5b17cee8de79a0f58f3586729328375b1f94ca80c3bfa93dd899a47
    index-Y0Cvq_Pb.css   d24197b4acfd97127855e7f39b580e5f0a58753b9e2baef3c43a533cc754748f

) — and they are what the app actually runs.

## Why they are here

The final `src/App.tsx` / `src/index.css` (the `fs-*` toolbar redesign) were **not
recoverable as source** — they exist only in this minified bundle (no sourcemap), and the
chat-log slices are version-mixed and unreliable. So instead of pretending the source tree
is final, the repo keeps the real final bundle here as an asset.

## ⚠ They are NOT the source of this repo

`src/` in this repo is the older, editable source tree (Dec-25 14:25 state: old toolbar,
`h-11` header, `fs-*` classes absent). `npm run build` from `src/` produces that older UI.
The shipped APK's UI comes from **these** files, not from `src/`.

Do not edit them (they're minified output). To change the UI: edit `src/`, rebuild
(`npx vite build --base ./`), and replace these assets with the fresh `dist/`.

## `fichero-local-api.js` is different

It is hand-written, readable **source** (the offline `/api/*` fetch shim, loaded from
`index.html` before the module script). It is not minified, and it is part of the Android
shell sources — keep it in sync with `LocalStudioApi.kt` / `MainActivity.kt`.

## index.html

It carries `<script src="./assets/fichero-local-api.js"></script>` before the module
script (added for the offline API), and the relative `./assets/...` paths (required for
the `file:///android_asset/www/index.html` origin).
