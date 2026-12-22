# Contributing to Pixscape Studio Free

Thank you for helping improve Pixscape Studio Free.

Pixscape Studio Free is the open-source foundation of Pixscape. It is not a
trial version. Pixscape Pro is separate, optional, proprietary, and focused on
advanced production tools. Pro/private features are not part of this public
Free repository.

## Requirements

- JDK 25 for Studio desktop and JDK 21 for the TeaVM player, matching `studioJavaVersion=25` and `htmlJavaVersion=21` in `gradle.properties`
- Gradle wrapper from this repository

## Build and Test

From a clean clone:

```powershell
.\gradlew.bat --console=plain compileJava test :html-player:compileJava
```

On Unix-like systems:

```sh
./gradlew --console=plain compileJava test :html-player:compileJava
```

Generated directories such as `.gradle/`, `build/`, `html-player/build/`, and their contents are local outputs and should not be committed.

## HTML Preview Template

Keep the [prebuilt player](src/main/resources/html-preview-template/README.md)
and `html-player/template.sha256` under version control. Previewing a project
uses its latest export and the bundled player. Refresh the player when its
inputs change, including local Runtime snapshots.

Use `publishToMavenLocal` from the Runtime root for both versioned modules.
From Studio Free, run each command separately with JDK 21 available.

```powershell
.\gradlew.bat --refresh-dependencies :html-player:refreshTeaVMConvention
.\gradlew.bat buildHtmlPreviewTemplate
.\gradlew.bat :html-player:checkHtmlPreviewTemplate checkHtmlPlayerLibreJsLicenses testHtmlPlayerLibreJsLicenseWrapping
```

The first command extracts the matching reflection and compilation convention.
The next Gradle invocation applies it. Use `-PrefreshHtmlPreviewTemplate=true`
to request a rebuild during resource processing. Packaging and `releaseValidation`
check the player inputs, both Runtime JARs, the embedded programs and common files.
Keep Apache-2.0 SPDX and LibreJS markers for Studio JavaScript and retain
third-party notices and licenses when regenerating the template.

## Issues and Pull Requests

GitHub Issues are used for reproducible technical bugs in Pixscape Studio Free.

Before opening a bug report:

- Search existing issues to avoid duplicates.
- Use the bug report form.
- Include clear steps to reproduce the issue.
- Explain the expected behavior and the actual behavior.
- Include your Pixscape Studio Free version, operating system, and relevant logs when possible.

General feedback, product ideas, partnerships, questions, or non-technical requests should be sent by email instead:

```text
info@pixscape.games
```

Security vulnerabilities must not be reported as public issues. Please follow the instructions in SECURITY.md.

Please keep pull requests focused. A good pull request usually describes the problem, explains the intended behavior, and includes a small test or manual validation note when practical.

By intentionally submitting a contribution to this repository, you agree that
your contribution is submitted under the Apache License, Version 2.0.
