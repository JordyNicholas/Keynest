# Checking a release and the Manager API image

Each of the eleven files uploaded to a GitHub release and each Manager API image that CI publishes comes with an **attestation**. An attestation is a signed statement, made by GitHub Actions and kept by GitHub, that says which workflow run on which commit of this repository built those exact bytes (ADR-0033 §5, T15). Anyone can check one with the GitHub CLI, signed in to any GitHub account; no Keynest account is needed. GitHub's automatic source archives are not attested.

## A release asset

Download the asset from the release page, then run:

```
gh attestation verify keynest-companion-0.2.0.zip --repo JordyNicholas/Keynest
```

The command succeeds only if a valid attestation from this repository covers the file's SHA-256. The eleven assets attested are `java.cdx.json`, `web.cdx.json`, `manifest.json`, `osv.json`, `keynest-companion-<version>.zip`, the four `keynest-<version>-<system>.zip` files and `keynest-<version>.jar` of the [`keynest` command](../manager/keynest-run.md), and `SHA256SUMS.txt`. To also confirm the workflow that made the release, add `--signer-workflow JordyNicholas/Keynest/.github/workflows/source-release.yml`.

Releases published before this check existed (0.1.0 and 0.1.1) have no attestations.

## The Manager API image

For an image published by the CI workflow's **Publish verified Manager API image** job:

```
gh attestation verify oci://ghcr.io/jordynicholas/keynest/manager-api@sha256:<digest> --repo JordyNicholas/Keynest
```

Two attestations are attached to the image in GHCR and kept on GitHub:

- **Provenance:** the commit and the workflow run that built and tested it.
- **SBOM:** a CycloneDX list of everything in the image, both operating-system packages and Java libraries. It comes from the CI scan of the same image bytes. To read it, add `--predicate-type https://cyclonedx.org/bom --format json`.

Always pull an image by its digest, not by a tag.

## The image scan

Every CI run builds the Manager API image and scans it with Trivy before the hosted smoke test. The run fails when the image holds a high or critical finding for which a fixed version exists. See [dependency scanning](dependency-scanning.md#container-image-scan).

## What this does and does not show

- It shows that the bytes came from this repository's workflow at a named commit, unchanged since. A release attestation is made just before the release is created, so a run that stopped after it leaves a valid attestation for files that no release carries; check the file you downloaded from the release page. It does not show that the code at that commit is free of flaws. A compromised maintainer account or a compromised workflow would produce valid attestations too.
- Manager Web's build and the Java library JARs are not release assets, because Web is built from source and Maven publication is deferred (D29). Each will be attested with an SBOM once it becomes one.
- The browser companion zip holds only Keynest's own code, with no third-party package, so it gets provenance and no SBOM. Its build tools are development dependencies and are not in the zip.
- An independent audit is still outside this evidence. It is the M3 budget decision.

## Post-quantum readiness (D11)

Attestations are signed through Sigstore's public instance with a short-lived ECDSA P-256 certificate, which is a classical signature. Neither Sigstore nor GitHub artifact attestations offer a post-quantum or hybrid signature yet. The trigger to move is Sigstore's public instance and `gh attestation verify` supporting ML-DSA or a hybrid signature. When that happens, the attestation steps change to it, and older attestations stay verifiable as they are.
