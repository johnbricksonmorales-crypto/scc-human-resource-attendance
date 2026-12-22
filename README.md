# SCC HUMAN RESOURCE attendance

A self-hosted HR event attendance app with an admin-only workspace, employee directory, event management, QR generation and scanning, and CSV export.

## Run locally

Requires Java 17 or newer. From PowerShell in this folder:

```powershell
.\run.bat
```

Or run the PowerShell launcher if preferred:

```powershell
powershell -ExecutionPolicy Bypass -File .\run.ps1
```

Open [http://127.0.0.1:8080](http://127.0.0.1:8080). On first launch, create the admin account with an email address and a password of at least 8 characters. The password is stored as a salted PBKDF2 hash. The admin screen and its data APIs require an authenticated admin session.

On sign-in, **Remember this device** optionally keeps the admin session for up to 30 days. It does not store the password; use it only on a trusted device. Without it, sessions last eight hours.

### Optional Google sign-in

Email and password sign-in works without Google configuration. To enable the Google button:

1. Create an OAuth 2.0 **Web application** client ID in Google Cloud.
2. Add the exact site origin (scheme, hostname, and port) to its **Authorized JavaScript origins**. Use HTTPS for deployed sites; localhost origins are suitable for local development.
3. Set the client ID before starting the server. In PowerShell:

   ```powershell
   $env:HR_GOOGLE_CLIENT_ID = 'your-client-id.apps.googleusercontent.com'
   .\run.ps1
   ```

The client ID is public configuration; do not put a client secret in the app. When Google is configured, the first admin can be created with an existing verified Google account, and later Google sign-in is accepted only for that admin email. A Google-created admin signs in with Google; no admin password is stored for that account. Google sign-up creates an app admin account; it does not create a Gmail account. Existing installations without a saved admin email can bind it on the first successful email-and-password sign-in.

## Use it as a website or app

The same site can be installed as a progressive web app (PWA). Serve it over HTTPS, then use **Install app** in a supported browser. On iPhone or iPad, use Safari on iOS/iPadOS 16 or newer and choose **Share → Add to Home Screen**. This is the supported target, not a guarantee for every older iPhone or iOS release; camera access also depends on device/browser permissions. The installed app uses the same server and attendance records as the website; it is not a separate native app.

The app shell can load offline. To use QR tools offline, sign in and load employee data while connected, then keep that authenticated page open: QR decoding and QR generation use the already-loaded data locally. Attendance is never queued or saved offline; reconnect and scan again to record it. Employee/event data is held only in page memory, not persistent browser storage. Offline sign-in or reopening/reloading the app while disconnected is not supported. Attendance records and all server data remain online-only.

## How attendance works

1. Add employees and plan an event from **Events**. Enter its name and date, or choose a day on the monthly calendar; upcoming events also appear on the dashboard.
2. Open **QR tools** on the Dashboard, select an employee, generate their unique QR pass, and download it to share privately.
3. Use the scanner in **QR tools** to select an open event and scan the employee pass, or let employees scan their pass and confirm attendance themselves.
4. Review the attendance log or download **Export CSV**.

The dashboard is the first item in the left navigation. Its data analysis summarizes check-ins from the last seven days, average check-ins per event, the most attended event, and attendance counts for the leading events.

Each QR holds an unguessable random token, not an employee's name or number. Check-ins are limited to one per employee per event. Closing an event disables further check-ins; it can be reopened by an admin.

## Privacy and consent

Review the in-app [Privacy Policy](static/privacy.html), [Terms of Service](static/terms.html), and [Cookie Policy](static/cookies.html) before deployment. They are general templates: the institution operating the server must add its approved privacy contact, retention schedule, and any local legal details. The operator is responsible for protecting the local data file and backups and for handling data access, correction, retention, and removal requests; the app has no self-service deletion feature.

Initial admin setup requires accepting the Terms of Service and acknowledging the Privacy Policy. An older installation without a saved acceptance timestamp is asked to accept them at the next successful sign-in. Adding an employee requires an administrator to confirm the employee received the Privacy Policy. Public and admin-scanner check-ins require an affirmative attendance consent confirmation, which is enforced by the server and included in CSV exports. The app's cookie notice explains its essential admin session cookie; it uses no app analytics or advertising cookies. No in-app subscription, payment, or usage fees are collected; hosting, domain, network, and optional third-party service charges may apply separately.

## Network deployment

The server binds to `127.0.0.1` by default. For employee phones on a private network, set `HR_HOST=0.0.0.0` and `HR_PORT` as needed, and put the app behind an HTTPS reverse proxy. Set `HR_COOKIE_SECURE=true` when HTTPS terminates at the proxy. The QR links use the host name through which an employee opens the app.

The admin camera scanner requires a secure browser context (HTTPS or localhost) and camera permission. If camera access is unavailable, choose **Scan QR code image** to read a QR from a photo instead.

For example, for a local development run:

```powershell
$env:HR_PORT = '8080'
.\run.ps1
```

Set `HR_DATA_FILE` to change the location of the local attendance data file. Protect this file and its backups as confidential HR records. Use HTTPS for any shared-network deployment; do not expose the unencrypted development server directly to the internet.

QR generation and scanning run locally using bundled libraries. The scanner processes camera frames in the browser; it sends the QR token, selected event, and consent confirmation to the attendance server.

## Deploy on Render

The app includes a Docker image and a Render Blueprint in `Dockerfile` and `render.yaml`. The Java backend is required; GitHub Pages cannot run attendance storage or the admin API.

1. Push the source to GitHub, then create a Render Blueprint from that repository.
2. Set `HR_BOOTSTRAP_KEY` when Render prompts for it. Use a long random secret, keep it out of GitHub, and save it securely; the first admin setup form will ask for it.
3. Choose an institution-approved Render region and a web-service plan that supports a persistent disk. If no region is specified, Render defaults to Oregon. The Blueprint attaches a 1 GB disk for attendance data; Render persistent disks require a paid service plan and may incur charges.
4. After the service is live, open its HTTPS URL and enter the setup key to create the first admin account.

The deployment refuses to start if the required setup key is missing. The key protects initial admin creation only; it is not used for normal sign-in. The Render Blueprint sets HTTPS cookies and stores attendance data under the persistent disk mount. Do not upload real attendance records, credentials, or `.env` files to the public source repository. Review the host's data location, access controls, retention, and backup policies before using real employee data.
