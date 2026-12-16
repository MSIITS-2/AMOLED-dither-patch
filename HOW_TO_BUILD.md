# AMOLED dither patch for Morphe YouTube (untested on a device)

## Build with GitHub (no Android Studio needed)
1. Create an empty public GitHub repo.
2. In Settings > Actions > General, set Workflow permissions to "Read and write".
3. Push the contents of this folder (including .github) to `main`:

       git init -b main && git add . && git commit -m "feat: add dither patch"
       git remote add origin https://github.com/YOU/REPO.git && git push -u origin main

4. Wait for the Release workflow under Actions. If it fails, copy the error log back to Claude.

## Install
1. In Morphe Manager, add https://github.com/YOU/REPO as a patch source.
2. Patch YouTube 21.35.448 with your usual Morphe patches plus "AMOLED dither video".

## Settings
Edit the constants at the top of extensions/extension/src/main/java/app/dither/Dither.java,
push with a `fix:` commit, then re-patch.
