# Contributing to AiPBX Android

Thank you for helping improve the AiPBX Android app! Bug fixes, translations,
and compatibility improvements are very welcome.

## Before Opening a Pull Request

Please run the local verification suite:

```bash
./gradlew testDebugUnitTest lintRelease
bin/tls_audit.sh
bin/edge_to_edge_audit.sh
```

- Keep changes focused on a single topic.
- Never bypass TLS certificate validation or introduce deprecated Android 15+
  window/edge-to-edge APIs.
- If you add or change user-facing strings, keep placeholder arguments (`%1$s`,
  `%1$d`, etc.) consistent across locale files.

## Contributor License Agreement (Dual-Licensing Notice)

The AiPBX Android repository is source-available and also offered under modest
Commercial / White-Label licenses so that revenue can go directly back into
covering Apple/Google developer fees, push infrastructure, and ongoing AiPBX
development.

By submitting a pull request, patch, issue snippet, or other code/asset
contribution ("Contribution") to this repository, you confirm and agree that:

1. You have the legal right and authority to submit the Contribution (and if
   created as part of your employment, your employer permits it).
2. You grant Mahir Gül a perpetual, worldwide, non-exclusive, royalty-free,
   irrevocable copyright and patent license — including the right to sublicense
   — to use, reproduce, modify, distribute, and relicense your Contribution
   under both the repository's [AiPBX Mobile Source-Available License](LICENSE)
   and any separate Commercial / White-Label License offered by Mahir Gül.
3. You retain copyright ownership of your own Contribution.

If you do not agree to these terms, please do not submit a Contribution.
