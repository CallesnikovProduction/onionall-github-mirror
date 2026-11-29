# README assets / Оформление README

Copy both README files and this entire `GitHub-Assets/` directory into the repository root. / Скопируй оба README и всю директорию `GitHub-Assets/` в корень репозитория. Регистр имени папки важен.

## Your cover / Твоя обложка

1. Put a PNG, JPEG or WebP image in `GitHub-Assets/cover/`. / Помести картинку в `cover/`. Recommended: 1200×400 or 2400×800 (3:1), preferably under 1 MiB. The default `contain` fit preserves the entire image; `cover` crops the edges.
2. From the repository root run / Из корня репозитория выполни:

```bash
python GitHub-Assets/build_readme_assets.py --header-only
```

Python 3.9+, no third-party dependencies. With several images, specify the input explicitly:

```bash
python GitHub-Assets/build_readme_assets.py --cover GitHub-Assets/cover/my-cover.png --fit cover --header-only
```

If the image is missing, the script produces the built-in placeholder. To force the placeholder, pass `--placeholder`. To rebuild all three SVGs, omit `--header-only`.

The generator embeds the raster image as a data URI inside `header.svg` so it does not rely on external resource loading in GitHub's SVG image context. It warns above 1 MiB and rejects covers above 5 MiB; compress oversized images before generating. Base64 increases image size by roughly one third. Use a well-compressed cover instead of a huge source asset. No network requests or arbitrary SVG input are used.

## Assets

| File | Purpose |
| --- | --- |
| `header.svg` | User-replaceable cover with a sweeping violet gradient border. |
| `architecture.svg` | Under the surface: simplified ownership/data flow, light pulses on edges. |
| `terminal.svg` | Research starts here: macOS-inspired command preview, blinking cursor. |
| `build_readme_assets.py` | Standard-library generator for all three SVGs. |

SVG animations use declarative SVG (SMIL), not JavaScript, GIF, external fonts or remote dependencies. Static text/geometry remains visible if animation is disabled. Reduced-motion styles hide moving accents. Native Markdown remains the source of truth for commands, architecture and project status. Do not substitute screenshot-like SVGs for real documentation.

After changing the cover, commit the generated `header.svg`; both README languages use the same SVGs. The source cover may also be committed if desired, but it is not required for rendering after embedding. GitHub's renderer may handle animation differently from local browsers; check the actual repository preview after pushing. / После замены обложки проверь отображение на GitHub.
