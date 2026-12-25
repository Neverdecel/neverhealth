# Contributing

Thank you for your help. This project is for one person and their own data. Small and clear changes have the
best chance.

> **Warning:** Never put health data in an issue, a pull request, a commit or a test. This includes
> screenshots, logs, `data/`, a database, and files from the band. GitHub keeps the text and the images,
> also after you delete them. Use the synthetic data of `uv run neverhealth demo`. Also delete keys, tokens
> and the serial number of the band.

## Before you start

1. For a bug, open an issue with the bug form. Give the command, the expected result and the actual result.
2. For a new feature or a change to a score, open an issue with the idea form first. Read the principles in
   [AGENTS.md](AGENTS.md). A change that asks the user for daily input does not fit this project.
3. For a vulnerability, follow [SECURITY.md](SECURITY.md).

## Run the tests

You need no band, no phone, no Polar account and no secrets. All test data is synthetic.

Python, with [uv](https://docs.astral.sh/uv/):

```bash
uv sync --locked
uv run pytest
```

Android, with JDK 17 and the Android SDK (platform 35). Set `JAVA_HOME` and `ANDROID_HOME` first:

```bash
cd android
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

GitHub Actions runs the same commands for each pull request. It also checks that the images in `docs/images/` show the
present app. After a change to a screen, make them again: [android/README.md](android/README.md), "Images for the
documentation".

The laptop and the phone calculate the same scores. After a change to a score, `Days.kt` or `ble.py`, also
run the parity check. It needs [mise](https://mise.jdx.dev/) with `java@temurin-17`. The output directory
must be outside the repository. The script replaces it:

```bash
uv run python -I .claude/skills/phone-test/scripts/parity.py /tmp/neverhealth-parity
```

## Code style

- Follow the style of the file that you change. Python lines have at most approximately 120 characters.
- Write code, comments and documentation in English. The messages of the command line and the app log are in
  Dutch. The screens of the phone app are in English.
- Write documentation in short sentences with simple words (ASD-STE100).
- Use type hints in Python. Add no dependency without a clear need.
- Add a test for each change in behavior. Do not weaken or delete a test to make a change pass.
- To change a score, follow "Change a method" in [docs/scores.md](docs/scores.md).

## Pull requests

1. Make a branch from `next`. `main` is the version that users install. When you make a fork, clear *Copy the `main`
   branch only*: if not, your fork has no `next`.
2. Make small commits. The subject line tells what the commit does, for example "Keep the recharge of the
   night that wins".
3. Open a pull request against `next`. GitHub selects `main` first, thus change the base branch. Tell what
   changes for the user, and which tests you ran.
4. A maintainer merges with a merge commit. Thus the small commits stay in the history.

Your contribution gets the license of this repository ([LICENSE](LICENSE)). Do not copy code from Polar, from
the examples of the Polar SDK, or from another app.
