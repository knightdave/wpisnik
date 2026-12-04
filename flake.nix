{
  description = "Wpisnik - Android dev shell";

  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

  outputs = { nixpkgs, ... }:
    let
      system = "x86_64-linux";
      pkgs = import nixpkgs {
        inherit system;
        config.allowUnfree = true;
        config.android_sdk.accept_license = true;
      };
      v = (builtins.fromTOML (builtins.readFile ./gradle/libs.versions.toml)).versions;
      buildToolsVersion = v.buildTools;
      compose = extra: pkgs.androidenv.composeAndroidPackages ({
        platformVersions = [ "${v.compileSdk}.${v.compileSdkMinor}" ];
        buildToolsVersions = [ buildToolsVersion ];
        includeEmulator = false;
        includeSystemImages = false;
        includeNDK = false;
      } // extra);
      shell = android: let sdk = "${android.androidsdk}/libexec/android-sdk"; in pkgs.mkShell {
        packages = [ pkgs.jdk21 android.androidsdk pkgs.git pkgs.gitleaks pkgs.jq pkgs.openssh pkgs.python3 pkgs.iproute2 pkgs.openssl ];
        JAVA_HOME = pkgs.jdk21.home;
        ANDROID_HOME = sdk;
        ANDROID_SDK_ROOT = sdk;
        GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdk}/build-tools/${buildToolsVersion}/aapt2";
      };
    in
    {
      devShells.${system} = {
        default = shell (compose { });
        emulator = shell (compose {
          platformVersions = [ "${v.compileSdk}.${v.compileSdkMinor}" v.minSdk v.gateImageNewest ];
          includeEmulator = true;
          includeSystemImages = true;
          systemImageTypes = [ "default" ];
          abiVersions = [ "x86_64" ];
        });
      };
    };
}
