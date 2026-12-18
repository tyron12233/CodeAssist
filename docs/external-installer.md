# Installing Runs with another app

When the user runs an Android app module, CodeAssist builds an APK and installs it with Android's package
installer. Another app on the device can offer to do that install instead. CodeAssist lists every app that
handles the action below under **Settings > Build Runtime > Install with**, and when the user picks one, Run
hands each built APK to that app and waits for its answer. Nothing else about Run changes: CodeAssist still
builds the APK, and it launches the app once the installer reports success.

CodeAssist does not know or care how the other app installs. This page is the whole contract between them.

## Declaring the activity

```xml
<activity
    android:name=".RunApkActivity"
    android:exported="true">
    <intent-filter>
        <action android:name="dev.ide.codeassist.action.RUN_APK" />
        <category android:name="android.intent.category.DEFAULT" />
        <data android:mimeType="application/vnd.android.package-archive" />
    </intent-filter>
</activity>
```

The activity's label (or the app's) is what the setting shows.

## What CodeAssist sends

`startActivity` with:

| | |
|---|---|
| action | `dev.ide.codeassist.action.RUN_APK` |
| data | a `content://` URI of the APK, type `application/vnd.android.package-archive`, readable through `FLAG_GRANT_READ_URI_PERMISSION` |
| `dev.ide.codeassist.extra.CONTRACT_VERSION` | `Int`, currently `1` |
| `dev.ide.codeassist.extra.PACKAGE_NAME` | `String`, the package the APK installs |
| `dev.ide.codeassist.extra.RESULT` | `PendingIntent` to send the answer through (see below) |

Copy the APK out of the URI as soon as the activity starts. The read grant lasts only as long as the activity
that received it, and an install often takes longer.

## Who is asking

Any app can start an exported activity, so an installer must check the caller before it installs anything.
The result `PendingIntent` names its creator, and that cannot be forged:

```kotlin
val reply = intent.getParcelableExtra<PendingIntent>("dev.ide.codeassist.extra.RESULT")
val caller = reply?.creatorPackage   // "com.tyron.code" for CodeAssist
```

Check the creator package, and check that its signing certificate is CodeAssist's (with
`PackageManager.hasSigningCertificate` or the package's signing info). Refuse the request otherwise.

## Answering

Fill in these extras and call `reply.send(context, 0, fillIn)`. Send as many progress messages as you like, then
exactly one final status.

| extra | type | |
|---|---|---|
| `dev.ide.codeassist.extra.STATUS` | `Int` | `0` installed, `1` failed, `2` cancelled by the user, `3` progress |
| `dev.ide.codeassist.extra.MESSAGE` | `String` | optional; shown in the Run console, one line per line |

On `0` CodeAssist launches the app. On `1` or `2` the Run ends there; CodeAssist does not fall back to the system
installer. With no final status after ten minutes, CodeAssist reports the install as unconfirmed.

## Versions

A later version only adds extras and statuses. An installer that sees a `CONTRACT_VERSION` higher than it knows
can still act on the extras listed here.
