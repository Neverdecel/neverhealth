# Security

## Report a vulnerability

Do not open a public issue for a vulnerability. Use the private report form of GitHub:

1. Open the tab *Security* of this repository.
2. Click *Report a vulnerability*.
3. Write what you found, the version or commit, and the steps to repeat it.

Use synthetic data only (`uv run neverhealth demo`). Never send health data, keys, tokens, an APK from
`neverhealth phone-setup`, or the logs of your phone.

One person maintains this project in their free time. There is no fixed time for an answer. Only the newest
commit on `main` gets fixes.

## What to protect

| Item | Risk | If another person has it |
|---|---|---|
| `.secrets/storage.key` | It can read all data in your bucket | Move the old key away. Make a new bucket, new tokens and a new key (`neverhealth keygen`). Run `neverhealth sync` and `neverhealth phone-setup`. Then delete the old bucket |
| `.env` | It holds the bucket tokens and the Polar client secret | Withdraw the tokens in Cloudflare, and make new ones |
| The APK from `neverhealth phone-setup` | It holds the phone token and your body data | Withdraw the phone token in Cloudflare. Then make a new token and build the app again |
| `data/` | It holds your health data without encryption | Use disk encryption on your laptop |

The phone and the laptop encrypt each record before the upload (libsodium sealed box). The storage provider
sees only ciphertext, object names, sizes and times. The object names contain dates and the kind of the
data, for example `raw/ble_sleep/2026-01-31.json.nh`.
