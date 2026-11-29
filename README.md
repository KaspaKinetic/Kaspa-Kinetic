# Kaspa Kinetic

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Platform: Android](https://img.shields.io/badge/Android-9.0%2B%20%7C%20Pure%20Kotlin-49EACB.svg)](https://github.com/KaspaKinetic/Kaspa-Kinetic/releases/latest)
[![Release: v1.0.0 Stable](https://img.shields.io/badge/Release-v1.0.0%20Stable-2D6A4F.svg)](https://github.com/KaspaKinetic/Kaspa-Kinetic/releases/tag/v1.0.0)

**A pure Layer-1, self-custodial, open-source Android wallet and SilverScript Covenants platform for Kaspa** — zero Google Play Services required.

**[Download Kaspa Kinetic v1.0.0 Stable APK](https://github.com/KaspaKinetic/Kaspa-Kinetic/releases/latest)**

---

## What's the Goal of Kaspa Kinetic?

> **"Making Kaspa and Covenants so easy to use that even your grandma could do it."**

We built a native Android wallet around our own custom design language called **Kinetic Aero** (hence the name *Kaspa Kinetic*), designed from day one to make everyday Kaspa usage and GUI Layer-1 covenants genuinely effortless — no command line, no coding knowledge, and no confusing crypto jargon required.

---

## What Sets Us Apart From Other Wallets?

Plenty of Kaspa wallets already exist, but many of them feel overly technical or lean on external websites and webview wrappers, which makes the experience slower, clunkier, and harder to trust. Others pack in tons of advanced tools all at once — great for power users, but overwhelming for everyday people who just want to send, hold, or lock their KAS safely.

Kaspa Kinetic solves this by keeping **every feature 100% native and built-in** (wallet, covenants, block explorer, live BlockDAG visualizer, network stats, portfolio performance, and offline QR scanner), paired with **plain-English explanations** so you always understand exactly what you are doing with your money before you tap confirm.

---

## Showcase

### Clean, Fast Kaspa Layer-1 Interface
<p align="center">
  <img src="docs/screenshots/dead-simple-gui.png" alt="Kaspa Kinetic — Clean Layer-1 Wallet Interface" width="760" />
</p>

### Native Pre-Made Consumer Covenants
<p align="center">
  <img src="docs/screenshots/consumer-covenants.png" alt="Kaspa Kinetic — Native Layer-1 Consumer Covenants" width="760" />
</p>

### Kinetic Aero Themes & Live Customization
<p align="center">
  <img src="docs/screenshots/custom-themes.gif" alt="Kaspa Kinetic — Kinetic Aero Theme & Wallpaper Customization" width="760" />
</p>

### Built-In Block Explorer, Network Stats, & Live BlockDAG
<p align="center">
  <img src="docs/screenshots/block-explorer-and-stats.gif" alt="Kaspa Kinetic — Built-In Block Explorer, Network Stats, and Live BlockDAG" width="760" />
</p>

### Advanced Self-Custody & L1 Power Tools
<p align="center">
  <img src="docs/screenshots/advanced-features.png" alt="Kaspa Kinetic — Advanced Wallet & Security Features" width="760" />
</p>

### Support the Kaspa Network
<p align="center">
  <img src="docs/screenshots/support-the-network.png" alt="Kaspa Kinetic — Burn Kaspa and Donate to Kaspa Miners" width="760" />
</p>

---

## Q&A

### Was AI used to build Kaspa Kinetic?

> Yes. I want to be upfront that AI assistance was used during development, which helped tremendously as a solo developer. Everything was still carefully planned, guided, and reviewed with hands-on human oversight and hours of real-world device testing, so it isn't AI slop. You can tell the moment you use it.

### What is the design?

> **TL;DR:** It's called **Kinetic Aero**, a custom Android design language crafted to look and feel like real, liquid optical glass. Floating bars and surfaces softly refract and blur your wallpaper behind them, glowing highlights follow your fingertip as you press, and every toggle, slider, and drawer responds with springy, elastic touch physics and crisp haptics so the whole app feels responsive and alive.

<details>
<summary><strong>Under the hood: Kinetic Aero technical specification</strong></summary>

- **Optical Glass Rendering (AGSL + Backdrop Capture):**
  - Custom `AGSL` lens refraction shader with **7-band chromatic edge dispersion**, subtle **3D rim depth**, and directional **45° specular catchlights** sampling live underlying wallpaper and scrolling viewport layers via `LayerBackdrop`.
  - Curvature-continuous **`0.607f` super-elliptical squircle** geometry (`ContinuousCornerShape`) across cards, buttons, pills, sheets, and dialogs — eliminating harsh circular-arc corner joins.
  - Optional **`ProgressiveGlassEdgeBand`** feathered top/bottom blur (OFF by default for maximum battery efficiency and crisp readability; toggleable anytime in Onboarding or Settings alongside full solid-contrast `Reduce Transparency` mode).
- **Elastic Spring & Touch Physics:**
  - Interruptible **`FluidSprings`** motion choreography across sheets, drawers, pills, dialogs, and segmented tabs.
  - Draw-phase **`drawFluidTouchSpotlight`** finger-tracking illumination and centered **`fluidPressShadow`** (`offsetY = 0.dp`) with zero recomposition during touch movement.
  - **`FluidMotionPhysics.rubberBandOffset`** micro-pull elasticity that automatically locks parent drawers and vertical scrollers once horizontal scrubbing passes `> 12px`, preventing accidental scroll conflicts.
  - Velocity-reactive **`withFrameNanos`** dynamic pill elongation and live **`TextHandleMove`** haptic detents on scrubbable switches, sliders, and segmented controls (with full `LayoutDirection.Rtl` mirroring).

</details>

---

## Core Features

### Self-Custodial Kaspa Layer-1 Wallet
- **Full BIP-39 / BIP-32 HD Support:** 12- and 24-word wallet generation (CSPRNG or physical dice-roll entropy), 12/15/18/21/24-word seed import with optional BIP-39 passphrase and legacy 12-word compatibility, BIP-340 Schnorr signing, and KIP-5 personal message sign/verify.
- **Watch-Only Cold Storage:** Import `kpub`, `ktub`, `xpub`, `tpub`, BIP-380 descriptors, raw Ledger APDU hex (`4104...`), or standalone Kaspa addresses.
- **Hardware-Backed Security:** Android Keystore / StrongBox AES-256-GCM encrypted seed vault, 6-digit PIN + BiometricPrompt unlock, configurable auto-lock timeouts, `FLAG_SECURE`, and screenshot detection.
- **Direct `kaspad` gRPC Networking:** Persistent bidirectional HTTP/2 `MessageStream` with a 3-tier decentralized node pool (`Automatic Scan`), `TLS Only`, and `Custom Node` support across Mainnet and Testnet-10.
- **Complete L1 Utilities:** Multi-wallet switching, UTXO inspector & one-tap UTXO compounding, KNS `.kas` / `.k` resolution, Contacts book, CSV transaction export, Burn Kaspa, and Donate to Kaspa Miners.
- **Built-In Explorer, Performance & Personalization:** Transaction/block/address/KNS explorer, live `NotifyBlockAdded` feed, interactive BlockDAG visualizer, Market & KAS-vs-BTC charts, Network & Mining metrics, paginated Top 10,000 Rich List, 100% local Ledger-style Profit & Loss (`Your Performance` + `Set Goal`) across **32 display currencies** (`USD`, `BTC`, `EUR`, `GBP`, `JPY`, `KRW`, `AUD`, `CAD`, `CHF`, `CNY`, `INR`, `BRL`, `TRY`, `SGD`, `HKD`, `NZD`, `MXN`, `ZAR`, `SEK`, `NOK`, `DKK`, `PLN`, `IDR`, `AED`, `SAR`, `THB`, `MYR`, `PHP`, `KES`, `NGN`, `GHS`, `COP`), switchable clockwork launcher icons, custom photo/GIF wallpapers, and **12 fully localized languages** (English, Spanish, Simplified Chinese, Traditional Chinese, Japanese, Korean, French, German, Portuguese, Russian, Arabic RTL, and Filipino).
- **Offline QR Scanner & Signed In-App Updater:** Built-in `CameraX` + `zxing-cpp` live camera and gallery QR scanner (zero ML Kit / Play Services), plus a cryptographically signed Ed25519 in-app updater with SHA-256 APK verification that strictly pauses automatic checks under `KAS Only Privacy Mode`.

### 7 Native Layer-1 SilverScript Covenants (Toccata v1)
All 7 consumer covenants compile directly on-device into Kaspa Script P2SH bytecode with `SilAbiArtifact` v1 metadata, unique per-vault salt, and pre-broadcast verification inside the on-device `KaspaScriptVm`:
1. **Hodl Time-Lock:** Absolute `tx.time` CLTV lock until your chosen date and time.
2. **Daily Spend Limit:** Stateful KIP-20 vault enforcing a capped spending allowance per reset window with immediate Day-1 spending, live availability readout, and a full-withdraw bypass date.
3. **Clawback Vault:** Two-stage KIP-20 security vault with a withdrawal delay period and zero-delay **Instant Alarm Clawback** straight to a hardcoded recovery address.
4. **Goal-Locked Piggy Bank:** Unlocks when your vault hits its target KAS savings goal, paired with a fallback unlock date so funds can never be stuck permanently.
5. **Dead Man's Switch:** Fixed-address relative `OP_CHECKSEQUENCEVERIFY` vault. Owner check-ins spend back to the exact same P2SH address (resetting the inactivity timer without invalidating the heir's `.kpass` and paying fees from normal wallet UTXOs when available); if the owner stops checking in, the heir can claim the full balance with `0.00 KAS`.
6. **Recurring Allowance / Subscription:** Self-advancing `tx.time` CLTV pool paying a fixed amount each cycle with deterministic schedule progression, keyless `0.00 KAS` recipient claiming via `.kpass`, and owner `Cancel & Reclaim` anytime.
7. **Cold-Only Address Whitelist:** Locks funds so they can only ever move to 1–3 pre-approved cold addresses, supporting partial spends and full-balance `Max` sweeps.

- **Open `.kinetic` Backups & Keyless `.kpass` Sharing:** AES-256-GCM encrypted backup archives ([`KINETIC_BACKUP_FORMAT.md`](KINETIC_BACKUP_FORMAT.md)), on-chain `KKCV1` seed-encrypted recovery payloads, public-safe `.kpass` claim files & QR codes (zero private keys), and universal `--utxoindex` node compatibility even without `--covenant-index`.

---

## Release Verification (`v1.0.0` Stable)

Every official APK release on GitHub includes `SHA256SUMS.txt` and an Ed25519-signed `update-manifest.json`.

- **APK Signing Certificate:** `CN=Kaspa Kinetic, O=Kaspa Kinetic, C=XX` (RSA-4096)
- **Certificate SHA-256:** `d05f7334892c366d0104b553774433ce983748f5a7cd4d02142aba4b84437688`
- **Update Manifest Ed25519 Public Key (Hex):** `4e3c66d2d6315fa3cde64c0766a3475b9336bf10b9e169f46a3d6e5d2afe84e5`

Verify a downloaded APK locally before installing:
```bash
sha256sum -c SHA256SUMS.txt
apksigner verify --verbose --print-certs Kaspa-Kinetic-v1.0.0.apk
```

---

## Building from Source

### Prerequisites
- JDK 17
- Android SDK (`compileSdk 35`, Build Tools `35.0.0`)

### Run Unit Tests
```bash
./gradlew testDebugUnitTest --no-daemon
```

### Build Debug APK
```bash
./gradlew assembleDebug --no-daemon
```
Output: `app/build/outputs/apk/debug/app-debug.apk`

### Build Release APK
To build an unsigned release APK:
```bash
./gradlew assembleRelease --no-daemon
```

To build a signed release APK, either create a gitignored `keystore.properties` in the project root:
```properties
storeFile=/path/to/your-release-keystore.jks
storePassword=YOUR_STORE_PASSWORD
keyAlias=YOUR_KEY_ALIAS
keyPassword=YOUR_KEY_PASSWORD
```
or pass environment variables `KK_KEYSTORE_PATH`, `KK_KEYSTORE_PASS`, `KK_KEY_ALIAS`, and `KK_KEY_PASS`, then run `./gradlew assembleRelease --no-daemon`.

---

## Support Kaspa Kinetic

> Enjoying the app? Kaspa Kinetic is free, open-source, and maintained by a solo developer. If you'd like to support ongoing development and maintenance, donations are always appreciated `<3`

- **Kaspa Address:**
```text
kaspa:qp2kf6gf8py4gy7xe77gkey54vxacc7xslxm5qcwfw268wwurfqacyznv5cuk
```

- **dot.k Address:**
```text
funding.k
```

- **Community & Contact:** [GitHub](https://github.com/KaspaKinetic/Kaspa-Kinetic) · [X (Twitter)](https://x.com/KaspaKinetic) · `kaspakinetic.kachat` (KaChat) · `kaspakinetic@gmail.com`

---

## License

Kaspa Kinetic is free, open-source software licensed under the **[GNU General Public License v3.0 (GPLv3)](LICENSE)**. We actively test every release, though like all open-source software, it is provided **"as-is"** without warranty of any kind.

Full third-party library and open-source ecosystem attributions are documented in [`NOTICE`](NOTICE), [`LICENSE-KASPIRE-APACHE-2.0`](LICENSE-KASPIRE-APACHE-2.0), and [`LICENSE-KASPIUM-MIT`](LICENSE-KASPIUM-MIT).
