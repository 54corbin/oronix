if [ -n "${HOME:-}" ] && [ -d "$HOME" ] && [ -w "$HOME" ]; then
  _oronix_ucfg="${XDG_CONFIG_HOME:-$HOME/.config}"
  if [ ! -e "$_oronix_ucfg/user-dirs.dirs" ]; then
    mkdir -p "$_oronix_ucfg" "$HOME/Desktop" "$HOME/Downloads" "$HOME/Templates" "$HOME/Public" "$HOME/Documents" "$HOME/Music" "$HOME/Pictures" "$HOME/Videos" 2>/dev/null || true
    if [ -d "$_oronix_ucfg" ] && [ -w "$_oronix_ucfg" ]; then
      printf '%s\n' \
        'XDG_DESKTOP_DIR="$HOME/Desktop"' \
        'XDG_DOWNLOAD_DIR="$HOME/Downloads"' \
        'XDG_TEMPLATES_DIR="$HOME/Templates"' \
        'XDG_PUBLICSHARE_DIR="$HOME/Public"' \
        'XDG_DOCUMENTS_DIR="$HOME/Documents"' \
        'XDG_MUSIC_DIR="$HOME/Music"' \
        'XDG_PICTURES_DIR="$HOME/Pictures"' \
        'XDG_VIDEOS_DIR="$HOME/Videos"' \
        > "$_oronix_ucfg/user-dirs.dirs" 2>/dev/null || true
    fi
  fi
  unset _oronix_ucfg
fi
