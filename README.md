# AirVote SMS Gateway

Station phones forward new voting SMS to the AirVote backend. The same APK serves every station. A station-scoped registration and an operator-selected SIM determine where messages go. AirVote handles chart routing, song matching, verification and counting.

## Prepare a station phone

1. Use a dedicated voting number. Configure and verify the selected station in AirVote **Admin control → Connections & queues → SMS gateways**. Enable SMS, set the voting prefix, select a three- or five-song limit and generate a pairing code.
2. Install the approved APK through a private distribution channel that grants the hard-restricted Android SMS permission. Set a device screen lock. Open the gateway and enter the HTTPS AirVote origin and the administrator’s code. Codes are valid for 15 minutes and can be used once.
3. Grant the SMS and SIM permissions. Select the voting SIM by slot and carrier and confirm with the phone’s screen lock. Leave the existing SMS app in place. Either SIM or Wi-Fi can provide internet access.
4. From a separate handset, send a test SMS to the official number. Repeat the exact same test to the other number on the phone. The official-number SMS should enter AirVote; the other SMS should stay on the phone. Test a normal OTP and an unrelated message on both lines. Check the handset’s gateway activity and the AirVote Incoming Votes source filter.
5. Test the screen locked, then with the internet disabled and restored. Confirm the device and carrier combination on the validation checklist before taking live votes.

Example for a station with the prefix `VOTE` and chart code `TOP20`:

```text
VOTE TOP20: Killer T - Mari Yechema # Ray Bopoto - Favour # Winky D - Ijipita
```

Use `#` between songs. The backend also accepts line breaks, commas and semicolons when the choices can be separated safely. Follow the station’s broadcast instructions for the prefix, chart code and number of songs.

## Diagnose delivery

- **No SIM identity:** Forwarding is blocked for that SMS. SIM slot, mobile-data SIM and phone-number guesses cannot establish the receiving SIM. Test the installer, device build and carrier combination; replace the test device if it cannot identify its receiving subscription reliably.
- **Permissions or SIM changed:** Check Android permission settings and reselect the official SIM. After force-stop, open the app again. Verify background capture with a real SMS after restart and after unlocking the phone.
- **Retrying or offline:** The encrypted queue keeps the original delivery ID and receipt time and retries when connectivity returns. The app clears the encrypted message body only after the server acknowledges that exact delivery.
- **Failed:** Check the on-device reason and use **Retry failed messages** after correcting a recoverable issue. An out-of-range receipt, a changed prefix or a conflicting ID requires administrator review.
- **Credentials revoked or lost:** Ask the administrator for a gateway rotation code and choose **Settings → Replace gateway credentials**. Rotation of an active registration preserves queued messages and their original identity. Use revocation to retire a gateway. Local unpairing requires a live server connection and an empty unsent queue.
- **Delivered:** AirVote has durably accepted the SMS. Check the station’s Incoming Votes and chart review screens for the individual songs.

## Build and signing

Use JDK 17 or later and Android SDK 35. The minimum Android version is 8.0 (API 26). Run `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest`. Run `./gradlew :app:connectedDebugAndroidTest` on a test device. A debug signing key is for testing.

Release signing requires an organization-controlled keystore. Configure `AIRVOTE_ANDROID_KEYSTORE`, `AIRVOTE_ANDROID_STORE_PASSWORD`, `AIRVOTE_ANDROID_KEY_ALIAS`, and `AIRVOTE_ANDROID_KEY_PASSWORD` locally or use the manual Android checks workflow with protected signing secrets. GitHub uses `AIRVOTE_SIGNING_KEY_B64` for the keystore bytes. Run `./gradlew :app:assembleRelease`, verify the APK with `apksigner verify --print-certs` and retain the signing key for future updates.

## Privacy and background operation

The receiver confirms the selected active subscription before decoding eligible message text. Missing or conflicting subscription IDs block the message. The app requires an explicit station prefix and a phone-number sender, and excludes common OTP and transaction notices. It reads new SMS broadcasts only. It requests no inbox, contacts, call history or SMS-sending permission. Credentials and pending SMS bodies are encrypted with Android Keystore-backed AES-GCM. Activity shows timing and delivery status. Delivered rows retain no SMS content and age out locally after 30 days.

Android exposes receiving subscription metadata on many devices, but it is not guaranteed by the public `SMS_RECEIVED` contract. Android may also restrict background capture or synchronization after a force-stop, before first unlock, or during device-specific power management. This is why the exact phone, installer and SIM combination must pass the pilot. The backend receives heartbeats through WorkManager and regards a device with no heartbeat for 40 minutes as offline.

## Release notes · 1.0.0 candidate

Adds station pairing, selected-SIM capture, encrypted offline delivery, status and troubleshooting, plus credential rotation and unpairing. The initial release supports setup by code. QR scanning and outgoing SMS are outside this version.

## Physical-device validation

Record device model, OS build, installer, carrier, SIM slot and result for each check using the pilot environment.

| Check | Expected result |
| --- | --- |
| Selected SIM 1 and selected SIM 2 | Only the confirmed receiving subscription queues eligible SMS. Test each selection separately. |
| Other SIM, missing ID, SIM swap/removal, revoked permissions | No wrong-SIM payload stored or forwarded. App displays degraded readiness or capture error. |
| eSIM and mixed SIM configurations | Pass the same subscription tests on every supported handset. |
| Multipart, misspellings, three and five songs | One receipt, distinct votes, uncertain songs visible in verification. |
| Offline, crash, reboot, screen-off and lost ACK | Recover queued messages after connectivity and supported Android recovery. One server receipt per delivery ID. |
| OTP and banking SMS | No capture, including on the selected SIM. |
| Force-stop and restart | Verify platform limits and recovery after opening the app. |
| Signed installation and sustained burst | Verify SMS permission, queue depth, acknowledgements and observed capacity. |
