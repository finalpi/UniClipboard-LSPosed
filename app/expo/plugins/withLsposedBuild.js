const { withAppBuildGradle } = require("expo/config-plugins");

const LIBXPOSED_MARKER = "// unic-libxposed-api";
const LIBXPOSED_SNIPPET = `    ${LIBXPOSED_MARKER}
    compileOnly 'io.github.libxposed:api:102.0.0'`;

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

module.exports = (config) =>
  withAppBuildGradle(config, (mod) => {
    if (mod.modResults.language !== "groovy") {
      throw new Error("Expected Groovy Android app/build.gradle");
    }
    mod.modResults.contents = patchAppBuildGradle(mod.modResults.contents);
    return mod;
  });
