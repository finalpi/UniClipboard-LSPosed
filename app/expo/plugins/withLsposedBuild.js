const fs = require("fs");
const path = require("path");
const {
  AndroidConfig,
  withAndroidManifest,
  withAppBuildGradle,
  withDangerousMod,
} = require("expo/config-plugins");

const LIBXPOSED_MARKER = "// unic-libxposed-api";
const LIBXPOSED_SNIPPET = `    ${LIBXPOSED_MARKER}
    compileOnly 'io.github.libxposed:api:102.0.0'`;

const LSP_SETTINGS_ACTIVITY = "app.uniclipboard.engine.lsposed.LspSettingsActivity";
const LSP_SETTINGS_ACTION = "app.uniclipboard.engine.action.LSP_SETTINGS";
const XPOSED_SETTINGS_CATEGORY = "de.robv.android.xposed.category.MODULE_SETTINGS";

function patchAppBuildGradle(contents) {
  if (contents.includes(LIBXPOSED_MARKER)) {
    return contents;
  }
  const depsBlock = /(\bdependencies\s*\{)/;
  if (!depsBlock.test(contents)) {
    throw new Error("Expected dependencies block in Android app/build.gradle");
  }
  return contents.replace(depsBlock, `$1\n${LIBXPOSED_SNIPPET}`);
}

function patchAndroidManifest(androidManifest) {
  const application = AndroidConfig.Manifest.getMainApplicationOrThrow(androidManifest);
  application.activity = application.activity || [];

  const hasSettingsActivity = application.activity.some(
    (entry) => entry.$ && entry.$["android:name"] === LSP_SETTINGS_ACTIVITY,
  );
  if (!hasSettingsActivity) {
    application.activity.push({
      $: {
        "android:name": LSP_SETTINGS_ACTIVITY,
        "android:exported": "true",
        "android:label": "@string/unic_lsp_settings_title",
        "android:launchMode": "singleTop",
        "android:theme": "@android:style/Theme.DeviceDefault.NoActionBar",
      },
      "intent-filter": [
        {
          action: [{ $: { "android:name": "android.intent.action.MAIN" } }],
          category: [{ $: { "android:name": XPOSED_SETTINGS_CATEGORY } }],
        },
        {
          action: [{ $: { "android:name": LSP_SETTINGS_ACTION } }],
          category: [{ $: { "android:name": "android.intent.category.DEFAULT" } }],
        },
      ],
    });
  }

  const mainActivity = AndroidConfig.Manifest.getMainActivityOrThrow(androidManifest);
  mainActivity["meta-data"] = mainActivity["meta-data"] || [];
  const hasShortcutsMeta = mainActivity["meta-data"].some(
    (entry) => entry.$ && entry.$["android:name"] === "android.app.shortcuts",
  );
  if (!hasShortcutsMeta) {
    mainActivity["meta-data"].push({
      $: {
        "android:name": "android.app.shortcuts",
        "android:resource": "@xml/unic_lsp_shortcuts",
      },
    });
  }

  return androidManifest;
}

function buildShortcutsXml(targetPackage) {
  return `<?xml version="1.0" encoding="utf-8"?>
<shortcuts xmlns:android="http://schemas.android.com/apk/res/android">
  <shortcut
    android:shortcutId="unic_lsp_settings"
    android:enabled="true"
    android:icon="@android:drawable/ic_menu_preferences"
    android:shortcutShortLabel="@string/unic_lsp_shortcut_short"
    android:shortcutLongLabel="@string/unic_lsp_shortcut_long">
    <intent
      android:action="${LSP_SETTINGS_ACTION}"
      android:targetPackage="${targetPackage}"
      android:targetClass="${LSP_SETTINGS_ACTIVITY}" />
  </shortcut>
</shortcuts>
`;
}

module.exports = (config) => {
  config = withAppBuildGradle(config, (mod) => {
    if (mod.modResults.language !== "groovy") {
      throw new Error("Expected Groovy Android app/build.gradle");
    }
    mod.modResults.contents = patchAppBuildGradle(mod.modResults.contents);
    return mod;
  });

  config = withAndroidManifest(config, (mod) => {
    mod.modResults = patchAndroidManifest(mod.modResults);
    return mod;
  });

  config = withDangerousMod(config, [
    "android",
    async (mod) => {
      const targetPackage =
        (mod.android && mod.android.package) ||
        (config.android && config.android.package) ||
        "app.uniclipboard.android";
      const xmlDir = path.join(
        mod.modRequest.platformProjectRoot,
        "app",
        "src",
        "main",
        "res",
        "xml",
      );
      fs.mkdirSync(xmlDir, { recursive: true });
      fs.writeFileSync(
        path.join(xmlDir, "unic_lsp_shortcuts.xml"),
        buildShortcutsXml(targetPackage),
        "utf8",
      );
      return mod;
    },
  ]);

  return config;
};
