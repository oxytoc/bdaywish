#!/usr/bin/env bash
# ============================================================
# Birthday App — JDK 21 (LTS): найти или автоматически установить.
#
# Режимы (вызов как скрипт):
#   bash scripts/jdk.sh ensure   — гарантировать пригодный JDK 21 и напечатать
#                                  его JAVA_HOME. Порядок поиска:
#                                    1) системная java ≥21 (тогда печатает пусто —
#                                       переопределять ничего не нужно);
#                                    2) .tools/jdk21 (ставится этим скриптом);
#                                    3) ~/.gradle/jdks (авто-скачанный foojay);
#                                    4) скачать Adoptium Temurin 21 (Adoptium API)
#                                       в .tools/jdk21 (локально для проекта,
#                                       gitignore — «склонировал и не думаешь»).
#                                  Печатает путь к JAVA_HOME или пустую строку.
#   bash scripts/jdk.sh resolve  — то же, но БЕЗ установки (без побочных эффектов):
#                                  печатает переопределение только если системной
#                                  java <17 нет/мало, а подходящий JDK найден;
#                                  используется Makefile для бутстрапа ./gradlew.
#
# Все сообщения — в stderr; stdout содержит только путь (или пусто).
# ============================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(dirname "$SCRIPT_DIR")"
JDK_DIR="$PROJECT_ROOT/.tools/jdk21"
JDK_VERSION=21
ADOPTIUM_BASE="https://api.adoptium.net/v3/binary/latest/${JDK_VERSION}/ga"

log()  { printf '[jdk.sh] %s\n' "$*" >&2; }

# Мажорная версия JDK по бинарнику java (пусто, если не вышло)
java_major() {
  "$1" -version 2>&1 | head -n1 | sed -E 's/.*"([0-9]+).*/\1/' || true
}

is_at_least() {
  local m
  m="$(java_major "$1")"
  [[ "$m" =~ ^[0-9]+$ ]] && (( m >= $2 ))
}

# JDK 21 из gradle-кэша (~/.gradle/jdks — foojay скачал его для демона/toolchain)
jdk_from_gradle_cache() {
  [[ -d "$HOME/.gradle/jdks" ]] || return 1
  local bin
  while IFS= read -r bin; do
    if is_at_least "$bin" "$JDK_VERSION"; then
      dirname "$(dirname "$bin")"
      return 0
    fi
  done < <(find "$HOME/.gradle/jdks" -maxdepth 6 -name java -path '*/bin/java' 2>/dev/null)
  return 1
}

jdk_from_tools() {
  if [[ -x "$JDK_DIR/bin/java" ]] && is_at_least "$JDK_DIR/bin/java" "$JDK_VERSION"; then
    echo "$JDK_DIR"
    return 0
  fi
  return 1
}

# Системная java ≥21 в PATH — годится, переопределение не нужно (пустой вывод)
jdk_from_system() {
  command -v java >/dev/null 2>&1 || return 1
  local bin
  bin="$(command -v java)"
  if is_at_least "$bin" "$JDK_VERSION"; then
    echo ""
    return 0
  fi
  return 1
}

# Скачать Adoptium Temurin JDK_VERSION в .tools/jdk21 (идемпотентно)
jdk_install() {
  if ! command -v curl >/dev/null 2>&1 && ! command -v wget >/dev/null 2>&1; then
    log "Для установки JDK нужен curl или wget"
    return 1
  fi

  local os arch url
  case "$(uname -s)" in
    Darwin) os=mac ;;
    Linux)  os=linux ;;
    *)
      log "Неподдерживаемая ОС для авто-установки JDK: $(uname -s)"
      log "Используй WSL или установи JDK ${JDK_VERSION} вручную"
      return 1
      ;;
  esac
  case "$(uname -m)" in
    arm64|aarch64) arch=aarch64 ;;
    x86_64)        arch=x64 ;;
    *)
      log "Неподдерживаемая архитектура: $(uname -m)"
      return 1
      ;;
  esac
  url="${ADOPTIUM_BASE}/${os}/${arch}/jdk/hotspot/normal/eclipse"

  mkdir -p "$PROJECT_ROOT/.tools"
  local tmp bin home
  tmp="$(mktemp -d "$PROJECT_ROOT/.tools/.jdk-tmp.XXXXXX")"

  log "Скачиваю Adoptium Temurin ${JDK_VERSION} (${os}/${arch}) в .tools/jdk21 ..."
  if command -v curl >/dev/null 2>&1; then
    curl -L --fail --retry 3 --progress-bar -o "$tmp/jdk.archive" "$url" \
      || { rm -rf "$tmp"; return 1; }
  else
    wget -O "$tmp/jdk.archive" "$url" || { rm -rf "$tmp"; return 1; }
  fi

  # Определяем формат архива по magic-байтам (tar.gz / zip) и распаковываем
  local magic
  magic="$(head -c 2 "$tmp/jdk.archive" | od -An -tx1 | tr -d ' \n')"
  local xdir="$tmp/x"
  mkdir -p "$xdir"
  case "$magic" in
    1f8b)
      tar -xzf "$tmp/jdk.archive" -C "$xdir" || { rm -rf "$tmp"; return 1; }
      ;;
    504b)
      # macOS: tar — это bsdtar, он умеет zip; Linux: fallback на unzip
      tar -xf "$tmp/jdk.archive" -C "$xdir" 2>/dev/null \
        || unzip -q "$tmp/jdk.archive" -d "$xdir" \
        || { rm -rf "$tmp"; return 1; }
      ;;
    *)
      log "Неожиданный формат архива (magic: ${magic})"
      rm -rf "$tmp"
      return 1
      ;;
  esac

  # macOS-архив Temurin: jdk-21.x+y/Contents/Home/bin/java — глубина 5, берём с запасом
  bin="$(find "$xdir" -maxdepth 6 -name java -path '*/bin/java' 2>/dev/null | head -n1 || true)"
  if [[ -z "$bin" ]]; then
    log "Не нашёл бинарник java внутри архива"
    rm -rf "$tmp"
    return 1
  fi
  home="$(dirname "$(dirname "$bin")")"
  if ! is_at_least "$home/bin/java" "$JDK_VERSION"; then
    log "Скачанный архив оказался не JDK ${JDK_VERSION}"
    rm -rf "$tmp"
    return 1
  fi

  rm -rf "$JDK_DIR"
  mv "$home" "$JDK_DIR"
  rm -rf "$tmp"
  log "Установлено: ${JDK_DIR} ($("$JDK_DIR/bin/java" -version 2>&1 | head -n1))"
  echo "$JDK_DIR"
}

cmd_ensure() {
  local home
  if home="$(jdk_from_system)"; then
    # Системная java уже ≥21 — переопределять ничего
    echo ""
    return 0
  fi
  if home="$(jdk_from_tools)"; then
    echo "$home"
    return 0
  fi
  if home="$(jdk_from_gradle_cache)"; then
    echo "$home"
    return 0
  fi
  jdk_install
}

cmd_resolve() {
  # Бутстрап ./gradlew нужен клиенту на любой java ≥17 (демон — всё равно 21)
  local home
  if [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/java" ]] \
     && is_at_least "${JAVA_HOME}/bin/java" 17; then
    echo ""
    return 0
  fi
  if command -v java >/dev/null 2>&1 && is_at_least "$(command -v java)" 17; then
    echo ""
    return 0
  fi
  if home="$(jdk_from_tools)"; then
    echo "$home"
    return 0
  fi
  if home="$(jdk_from_gradle_cache)"; then
    echo "$home"
    return 0
  fi
  # Ничего не найдено — печатаем пусто; ./gradlew сообщит своё, а подсказка —
  # в выводе setup.sh / Makefile
  echo ""
}

mode="${1:-}"
case "$mode" in
  ensure)  cmd_ensure ;;
  resolve) cmd_resolve ;;
  -h|--help)
    echo "Использование: bash scripts/jdk.sh <ensure|resolve>" >&2
    exit 0
    ;;
  *)
    echo "Использование: bash scripts/jdk.sh <ensure|resolve>" >&2
    exit 1
    ;;
esac