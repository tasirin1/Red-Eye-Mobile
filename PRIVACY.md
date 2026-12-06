# Privacy Policy — Red Eye / Parental Control

## What this app does
This app helps parents supervise their child's device. With the device owner's
permission it collects SMS messages, call history, contacts, location,
photos, and screen captures. Screen captures use either the Android
screen-capture consent you approve in Setup or, if you turn it on, an
accessibility service. Screenshots are only one of that service's jobs: it
also processes accessibility events for usage and session tracking, tamper
protection, watch-word alerts, and app-open alerts (including apps opened
at night).

## Where data goes
Collected data is sent **only** to the Telegram bot configured by the parent
in the app's Setup page. Data is never sold and never shared with third
parties.

> Note: notification forwarding includes the text of incoming notifications
> (this can contain one-time codes, bank alerts, or private messages), and
> photos, video, screen captures, audio clips, and location are sent on
> demand via bot commands. One protection applies before forwarding: with
> OTP masking on (the default), text that contains an OTP keyword or a
> code-shaped digit pattern is masked first, so detected codes are not sent
> in the clear; text without those markers is forwarded as-is. Everything
> sent to the bot is stored by Telegram under the operator's account and its
> retention policy.

## Control
Monitoring can be stopped at any time by disabling it in the app or by
uninstalling the app. If Device Admin is active, uninstalling is blocked by
Android until you turn off Device Admin for this app in Settings first.

The optional bot access PIN is stored in the app's encrypted preferences. It
is included in encrypted settings backups so it can be restored, and it is
kept when the bot token changes. Clearing credentials removes it from the app.
A `/login` message is deleted from the Telegram chat after it is processed.

## Contact
The app operator (the parent who configured the bot) is the data controller.
