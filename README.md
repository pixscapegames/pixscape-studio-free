<img src="pixscape_logo.png" alt="Pixscape logo" width="80">

# Pixscape Studio Free

[![Version](https://img.shields.io/badge/version-0.5.0-orange.svg)](CHANGELOG.md)<br>
[![Platforms](https://img.shields.io/badge/platforms-Windows%20%7C%20Linux%20%7C%20macOS%20%7C%20Android%20%7C%20HTML5-green.svg)](#get-started)<br>
[![Java](https://img.shields.io/badge/Java-25-blue.svg)](#build-from-source)<br>
[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSE)<br>

**Create 2.5D worlds from 2D artwork. Build visually. Write gameplay in Java.**

Pixscape Studio Free is an open-source scene editor built on LibGDX. Give sprites and tiles depth with elevated scenery, spatial ordering, lighting and shadows, or build traditional 2D games.

[Download Studio](https://pixscape.games/) · [Documentation](https://pixscape.games/docs) · [Runtime](https://github.com/pixscapegames/pixscape-runtime) · [Changelog](CHANGELOG.md)

![Pixscape Studio Free](assets/readme/pixscape-studio-free.png)

## Bring your 2D artwork into a 2.5D world

- **Build depth into your scene.** Define wall volumes and actor footprints so characters can move in front of and behind scenery.
- **Light the world.** Place point and cone lights, adjust shadows and add normal maps. Choose Sprite or Ground surfaces and edit altitude directly on the canvas.
- **Work across scenes.** Drag sprites, animations and particles onto the canvas while atlases pack in the background. Copy and paste between scenes in the same project.
- **Import Tiled maps.** Add orthogonal and isometric TMX maps to the active scene layer and reuse shared tilesets.
- **Compose reusable Game Objects.** Combine sprites, animations, Box2D bodies and joints in a hierarchy. Find saved objects by their thumbnails in the Assets panel.
- **Align animation clips.** Set an anchor for each clip to keep characters in place when switching between frames of different sizes.
- **Design your HUD visually.** Arrange widgets, edit their properties and try the interface in interactive test mode.
- **Preview desktop and web games.** Run a scene on the desktop or open HTML Preview in your browser with the bundled TeaVM player.

## Saving a scene and updating the game

Use **File → Save Current Tab** or **Ctrl+S** to save the active scene, HUD or Game Object. **Save All** (**Ctrl+Shift+S**) includes modified tabs in the background. Choosing **Yes** when closing a modified tab saves just that document. Neither save command needs an export folder or starts atlas packing. Work started by a graphic edit can finish independently.

**Desktop Preview** and **HTML Preview** run the current game with your unsaved edits, including other open tabs. Preview uses a private temporary folder and leaves your saved files and personal export alone. Finish or cancel pending resource edits first. Close the Desktop player before running another Preview. Each HTML launch replaces the previous local server and URL. You can still undo edits or close a tab without saving.

Use **File → Save As…** to duplicate the project and current edits in a separate empty folder. Studio checks the copy, opens it on the current scene and starts a fresh Undo/Redo history. The original project and your exported game stay unchanged. If copying or validation fails, keep working in the original session. Check the destination for any partial files before retrying.

Choose **File → Save All and Export** to save all modified documents and deliver the saved game. Use a dedicated export folder outside the Studio project. Stop any running copies and check the path before confirming replacement of the entire `pixscape-project` folder. Keep your own files elsewhere. If saving stops partway through, completed saves remain and Studio skips the export. Cancelling replacement or encountering a delivery error also leaves completed saves in place.

## Atlas filtering

In **Project Settings**, use **Scene Atlas filtering** for sprites, tiles, particles and normal maps. Use **HUD Atlas filtering** for interface images, font pages and skins.

- **MIN** controls how textures look when reduced. Try `Linear` to smooth fine detail.
- **MAG** controls how textures look when enlarged. Try `Nearest` for crisp pixel art and `Linear` for smoother HUD text.

All four settings default to `Linear` and work without mipmaps. The project stores them as `sceneAtlasMinFilter`, `sceneAtlasMagFilter`, `hudAtlasMinFilter` and `hudAtlasMagFilter`.

Saving the settings updates open views without repacking the atlas. Desktop and HTML Preview apply the filters on launch. Export the project again to apply the new settings to a distributed game.

## Tiled maps and layers

Choose **File → Import → Tiled map (.tmx)** to import a map into the active scene layer.
Studio keeps tile, object and image layers separate. You can move maps and tile layers,
use fractional tile-layer offsets and undo or redo edits. Image layers retain their transforms.

Object layers support editable sprites, Game Objects, rectangles and polygons, including
concave shapes without physics. Maps and their layers cannot become Game Object assets
or own actor footprints. Configure tile collisions and Spatial volumes separately.

## From editor to game

1. **Create or import** your assets and scenes.
2. **Configure** animation, physics, lighting, particles and HUD screens.
3. **Preview and export** your project, then write gameplay in Java with Pixscape Runtime.

Studio and Runtime are both open source under Apache 2.0. You can use LibGDX directly alongside Pixscape.

**Studio 0.5.0 uses Runtime 0.5.0.** The default multipass renderer supports multiple lights. The experimental Forward renderer supports one active light at a time. You can toggle normal maps for the entire scene.

## Get started

[Download Pixscape Studio Free](https://pixscape.games/) and follow the [documentation](https://pixscape.games/docs).

The editor runs on **Windows, Linux and macOS**. Games can also target **Android** and **HTML5/WebGL2** through Pixscape Runtime. iOS/RoboVM is not an officially tested target.

Studio runs on **Java 25**. Both Runtime modules and the HTML Preview player target **Java 21**. Desktop games require Java 21 or later.

HTML Preview opens a temporary game in your system browser. The prebuilt TeaVM player uses WasmGC when available and can fall back to JavaScript before the game starts. Both targets require WebGL2.

## Build from source

<details>
<summary><strong>Build, test and refresh HTML Preview</strong></summary>

Install JDK 25 for Studio and JDK 21 for the TeaVM player. Gradle selects both through Java toolchains. Use matching versions of `pixscape-runtime` and `pixscape-runtime-teavm`. If your checkout resolves Pixscape from Maven Local, publish both Runtime modules there first. See the [contributor guide](CONTRIBUTING.md#html-preview-template).

```sh
./gradlew --console=plain compileJava test :html-player:compileJava
```

Studio includes the prebuilt player in `src/main/resources/html-preview-template/`. You can preview projects without rebuilding it. After changing the Runtime version or player inputs, run these commands separately.

```sh
./gradlew --refresh-dependencies :html-player:refreshTeaVMConvention
./gradlew buildHtmlPreviewTemplate
./gradlew :html-player:checkHtmlPreviewTemplate checkHtmlPlayerLibreJsLicenses testHtmlPlayerLibreJsLicenseWrapping
```

On Windows, use `.\gradlew.bat` in PowerShell.

Keep the template and `html-player/template.sha256` together in version control. See the [template notes](src/main/resources/html-preview-template/README.md) for WasmGC and JavaScript diagnostics.

</details>

<details>
<summary><strong>Linux distribution packages</strong></summary>

```sh
./gradlew linuxTarGz
./gradlew appImage -Pappimagetool=/path/to/appimagetool
```

Packages are written to `build/distributions/`. AppImage requires an external `appimagetool`, supplied by the property above, `APPIMAGETOOL`, or `PATH`.

</details>

## License

Source code is licensed under [Apache 2.0](LICENSE). See also [NOTICE](NOTICE).
Pixscape names, logos and branding are covered separately by the [trademark policy](TRADEMARK.md).
