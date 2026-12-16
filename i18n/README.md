# Translations

Lanterna is written in English. Other languages are one file each here: `de.json`, `fr.json`, `es.json`, `it.json`, `pt.json`, `nl.json`, `pl.json`. Each maps the English text to the translation.

They were machine-made, so the menu terms are right but the wording can be stiff. Corrections from native speakers are very welcome: edit the file and open a pull request, or open an issue with "wrong → better" lines.

- `{0}`, `{1}` are values filled in by the app (numbers, names). Keep each one.
- Keep it short: most text sits on buttons and menu rows on a TV.
- `source.json` lists every English string and where it comes from. `notes.json` has notes for tricky ones.
- New language: copy one file, translate the values, add the code to `LANGS` in `scripts/i18n.py` and `app/.../Lang.kt`.

Maintainers: `python3 scripts/i18n.py extract` after changing app text, `python3 scripts/i18n.py missing` to see gaps, `python3 scripts/i18n.py build` to write the app's copies in `app/helper/src/main/assets/i18n/`.

The XGIMI settings overlay reads XGIMI's Chinese menus (`app/helper/src/main/assets/xgimi_zh_en.json`), turns them into English, then into your language with these same files.
