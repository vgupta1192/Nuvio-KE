# Security

## Reporting a vulnerability

Please report security problems privately through GitHub's private vulnerability reporting:
[open a private report](https://github.com/Arshad-Kamal/Nuvio-KE/security/advisories/new). Don't file a public issue
for them. Include the app version (Settings › About), what an attacker can do, and the steps to reproduce.

Problems that also happen in NuvioMedia's official app belong with [NuvioMedia](https://github.com/NuvioMedia/NuvioTV).

## Release signing certificate

Every Nuvio KE APK on the [releases page](https://github.com/Arshad-Kamal/Nuvio-KE/releases) is signed with one
certificate. Its SHA-256 is:

```
78fc25d0386f16a291f7459429dccf1d80ddaf8c38b2bb4ded4340347743c6e8
```

Check an APK before you install it with `apksigner verify --print-certs <file>.apk` (Android SDK build-tools): it
must verify, list one signer only, and its line `Signer #1 certificate SHA-256 digest` must show that value. An APK
signed with anything else did not come from this repo. The app's own update check refuses any download signed by a
different certificate than the installed app.
