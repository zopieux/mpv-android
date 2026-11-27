{
  description = "mpv-android development environment";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
  };

  outputs = { self, nixpkgs }:
    let
      systems = [ "x86_64-linux" ];
      forEachSystem = nixpkgs.lib.genAttrs systems;
    in
    {
      devShells = forEachSystem (system:
        let
          pkgs = import nixpkgs {
            inherit system;
            config = {
              allowUnfree = true;
              android_sdk.accept_license = true;
            };
          };

          buildToolsVersion = "36.0.0";
          latestBuildToolsVersion = "36.1.0";
          ndkVersion = "30.0.16248370";
          ndkShortVersion = "r30";
          jdk = pkgs.jdk21;

          android = pkgs.androidenv.composeAndroidPackages {
            cmdLineToolsVersion = "23.0";
            platformToolsVersion = "37.0.3";
            buildToolsVersions = [ buildToolsVersion latestBuildToolsVersion ];
            platformVersions = [ "36" ];
            includeNDK = true;
            ndkVersions = [ ndkVersion ];
            includeCmake = false;
            includeEmulator = false;
            includeSystemImages = false;
          };
          androidSdk = android.androidsdk;

          gasPreprocessorSrc = pkgs.fetchFromGitHub {
            name = "gas-preprocessor-src";
            owner = "FFmpeg";
            repo = "gas-preprocessor";
            rev = "ac1836309c2e77023c228b7184485597286289d3";
            hash = "sha256-XSBgetwYi+nJnXiul9tX7dYMr4Qg58lsc4uK0r5yOSI=";
          };

          gasPreprocessor = pkgs.runCommand "gas-preprocessor" {
            nativeBuildInputs = [ pkgs.perl ];
          } ''
            mkdir -p "$out/bin"
            install -m755 "${gasPreprocessorSrc}/gas-preprocessor.pl" "$out/bin/gas-preprocessor.pl"
            patchShebangs "$out/bin/gas-preprocessor.pl"
          '';

          deps = {
            mbedtls = pkgs.fetchzip {
              name = "mbedtls-src";
              url = "https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-3.6.8/mbedtls-3.6.8.tar.bz2";
              hash = "sha256-hbwD8EaAwsV8AyhmCKqR5IyPNt9daqAl+f0thD+63nY=";
            };
            dav1d = pkgs.fetchFromGitHub {
              name = "dav1d-src";
              owner = "videolan";
              repo = "dav1d";
              rev = "114adddfa8b6f783c3deff10fe61b112329f1810";
              hash = "sha256-yDeoGM8DtB1YTwQpEkUdEA/jq5tXwKWsuenKbkSXklU=";
            };
            ffmpeg = pkgs.fetchFromGitHub {
              name = "ffmpeg-src";
              owner = "FFmpeg";
              repo = "FFmpeg";
              rev = "n9.1";
              hash = "sha256-XK9nk9wqoINbMqjTE6dWm4E5b3wmke4vsqeHshgu6UQ=";
            };
            freetype2 = pkgs.fetchFromGitLab {
              name = "freetype2-src";
              domain = "gitlab.freedesktop.org";
              owner = "freetype";
              repo = "freetype";
              rev = "VER-2-15-0";
              fetchSubmodules = true;
              hash = "sha256-BigmaQbdaG7cjFUZL/2R8SvstOAiwf/u7vvCxNpTRVY=";
            };
            fribidi = pkgs.fetchzip {
              name = "fribidi-src";
              url = "https://github.com/fribidi/fribidi/releases/download/v1.0.18/fribidi-1.0.18.tar.xz";
              hash = "sha256-PsyNWwJGy4hcj6Ozu9pT/jsSIWlmW9TdbZjz1k1RsWA=";
            };
            harfbuzz = pkgs.fetchzip {
              name = "harfbuzz-src";
              url = "https://github.com/harfbuzz/harfbuzz/releases/download/15.2.0/harfbuzz-15.2.0.tar.xz";
              hash = "sha256-8RuQW0tdklI++gdsCp4HHiZcBQ6fIAukHiti5udjdZc=";
            };
            unibreak = pkgs.fetchzip {
              name = "unibreak-src";
              url = "https://github.com/adah1972/libunibreak/releases/download/libunibreak_8_0_1/libunibreak-8.0.1.tar.gz";
              hash = "sha256-KBSV2IGrFGTI13CmJXzGMeA7wr+Kykvm8xZesC+uHUc=";
            };
            libxml2 = pkgs.fetchzip {
              name = "libxml2-src";
              url = "https://gitlab.gnome.org/GNOME/libxml2/-/archive/v2.15.4/libxml2-v2.15.4.tar.gz";
              hash = "sha256-NHk5HIGBRmWwRbX2JMBmMDiIDdee2atZEfhz3QTgcOo=";
            };
            fontconfig = pkgs.fetchzip {
              name = "fontconfig-src";
              url = "https://gitlab.freedesktop.org/fontconfig/fontconfig/-/archive/2.18.4/fontconfig-2.18.4.tar.gz";
              hash = "sha256-EmjfUURCJ9QuHkzqChRYAkfmA2it6pSq4AAK/CkurM0=";
            };
            libass = pkgs.fetchFromGitHub {
              name = "libass-src";
              owner = "libass";
              repo = "libass";
              rev = "841c52561c39df6767e3948efa8e5307efb11f1f";
              hash = "sha256-dYeBvfv8W9vqsBcwI1qj8yM6WVPdtnh9n5q2YkUj0FY=";
            };
            lua = pkgs.fetchzip {
              name = "lua-src";
              url = "https://www.lua.org/ftp/lua-5.2.4.tar.gz";
              hash = "sha256-+GzRn/t1VyFTwGiKsZYkWynPK5ypCpzKBOYavsqWEc8=";
            };
            libplacebo = pkgs.fetchFromGitHub {
              name = "libplacebo-src";
              owner = "haasn";
              repo = "libplacebo";
              rev = "bfdb8dec6ef659a3c2dcb8c976f99b740635cf0f";
              fetchSubmodules = true;
              hash = "sha256-mb3X0WEcNwAp2oe99GxdOmF5i5HQfk6oRq8t4GRoB8Y=";
            };
            curl = pkgs.fetchzip {
              name = "curl-src";
              url = "https://curl.se/download/curl-8.23.0.tar.gz";
              hash = "sha256-Id6GppxK0OyBk4s8Uv1Ok88ysyNhPRj9MpMKUAQZFaM=";
            };
            mpv = pkgs.fetchFromGitHub {
              name = "mpv-src";
              owner = "mpv-player";
              repo = "mpv";
              rev = "1eab28e7b5adab874dbe3dc5bb3883ec34be3d94";
              hash = "sha256-GcNpIMkerpPFu70aOlnauYOwO2QqIIajLB5fBxuM6no=";
            };
          };

          syncDepsScript = pkgs.lib.concatStringsSep "\n" (
            pkgs.lib.mapAttrsToList (name: src: ''sync_dep "${name}" "${src}"'') deps
          );
        in
        {
          default = pkgs.mkShell rec {
            packages = [
              androidSdk
              jdk
              # Unwrapped prevents gradle-setup-hook from forcing a temporary GRADLE_USER_HOME.
              pkgs.gradle_9-unwrapped
              pkgs.kotlin
              pkgs.ktlint
              pkgs.autoconf
              pkgs.automake
              pkgs.libtool
              # Unwrapped avoids nixpkgs' pkg-config wrapper injecting host paths during cross-builds.
              pkgs.pkg-config-unwrapped
              pkgs.meson
              pkgs.ninja
              pkgs.gperf
              pkgs.nasm
              (pkgs.python3.withPackages (ps: [ ps.jinja2 ps.impacket ]))
              pkgs.perl
              pkgs.git
              pkgs.which
              pkgs.unzip
              pkgs.zip
              gasPreprocessor
            ];

            ANDROID_HOME = "${androidSdk}/libexec/android-sdk";
            ANDROID_SDK_ROOT = "${androidSdk}/libexec/android-sdk";
            ANDROID_NDK_ROOT = "${ANDROID_SDK_ROOT}/ndk/${ndkVersion}";
            JAVA_HOME = "${jdk.home}";
            GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${ANDROID_SDK_ROOT}/build-tools/${latestBuildToolsVersion}/aapt2";

            shellHook = ''
              # Clear host toolchain vars exported by stdenv so cross-compiles don't pick up host ld/nm/strip.
              unset AR AS CC CXX LD NM OBJCOPY OBJDUMP RANLIB READELF SIZE STRINGS STRIP
              export GRADLE_USER_HOME="''${GRADLE_USER_HOME:-$HOME/.gradle}"

              repo_root=$(git rev-parse --show-toplevel 2>/dev/null || pwd)

              cat <<EOF > "$repo_root/local.properties"
              # Auto-generated by Nix flake devShell
              sdk.dir=$ANDROID_HOME
              EOF
              cat <<EOF > "$repo_root/ndk.properties"
              # Auto-generated by Nix flake devShell
              ndkVersion=${ndkVersion}
              ndkRoot=$ANDROID_NDK_ROOT
              EOF

              mkdir -p "$repo_root/buildscripts/sdk/bin" "$repo_root/buildscripts/deps"
              link_path() {
                local target="$1" link="$2"
                if [ -e "$link" ] && [ ! -L "$link" ]; then
                  rm -rf "$link"
                fi
                ln -sfnT "$target" "$link"
              }
              link_path "$ANDROID_HOME" "$repo_root/buildscripts/sdk/android-sdk-linux"
              link_path "$ANDROID_NDK_ROOT" "$repo_root/buildscripts/sdk/android-ndk-${ndkShortVersion}"
              link_path "${gasPreprocessor}/bin/gas-preprocessor.pl" "$repo_root/buildscripts/sdk/bin/gas-preprocessor.pl"

              # Build scripts mutate source trees in place (autogen, config.py, make), so copy writable trees.
              sync_dep() {
                local name="$1" src="$2"
                local dst="$repo_root/buildscripts/deps/$name"
                if [ -e "$dst" ]; then
                  [ -f "$dst/.nix-src" ] || return 0
                  [ "$(cat "$dst/.nix-src")" != "$src" ] || return 0
                  rm -rf "$dst"
                fi
                rm -rf "$dst.tmp"
                cp -a --no-preserve=ownership "$src" "$dst.tmp"
                chmod -R u+w "$dst.tmp"
                printf '%s\n' "$src" > "$dst.tmp/.nix-src"
                mv "$dst.tmp" "$dst"
              }
              ${syncDepsScript}
            '';
          };
        });
    };
}
