package com.termfold.app.linux

/** App-store category chips. */
internal enum class AppCategory(val label: String) {
    ALL("All"),
    DEV_TOOLS("Dev Tools"),
    EDITORS("Editors"),
    BROWSERS("Browsers"),
    GRAPHICS("Graphics"),
    UTILITIES("Utilities"),
    TERMINAL("Terminal"),
}

private val browsers = setOf(
    "firefox", "firefox-esr", "chromium", "chromium-browser", "epiphany-browser", "epiphany",
    "midori", "falkon", "netsurf-gtk", "netsurf", "surf", "qutebrowser", "lynx", "w3m",
)
private val editors = setOf(
    "mousepad", "gedit", "kate", "kwrite", "leafpad", "pluma", "xed", "featherpad", "code",
    "codium", "sublime-text", "vim", "vim-tiny", "neovim", "nano", "emacs", "micro", "geany",
)
private val graphics = setOf(
    "gimp", "inkscape", "blender", "krita", "krita-data", "imagemagick", "eog", "ristretto",
    "gwenview", "feh", "viewnior", "darktable", "rawtherapee", "kcolorchooser", "gcolor2",
    "pinta", "my paint", "mypaint", "librecad", "freecad", "kdenlive", "obs-studio",
)
private val terminals = setOf(
    "xterm", "uxterm", "rxvt", "rxvt-unicode", "terminator", "tilix", "lxterminal", "xfce4-terminal",
    "gnome-terminal", "kitty", "alacritty", "foot", "sakura", "qterminal",
)
private val devTools = setOf(
    "git", "git-gui", "gitk", "meld", "diffuse", "vim", "neovim", "code", "codium",
    "python3", "python3-idle", "python3-tk", "thunderbird", "meld", "d-feet", "ghex", "okteta",
    "wireshark", "kdesdk-thumbnailers", "postman", "httpie", "gh", "nodejs", "npm", "sqlitebrowser",
    "mysql-workbench", "pgadmin3", "pgadmin4", "retext", "zeal", "devhelp", "glade", "qtcreator",
    "arduino", "kicad", "kicad-demos", "gtk-3-examples", "qt5-assistant",
)
private val utilities = setOf(
    "galculator", "qalculate-gtk", "xclock", "file-roller", "ark", "engrampa", "thunar", "nemo",
    "nautilus", "pcmanfm", "pcmanfm-qt", "dolphin", "caja", "vlc", "rhythmbox", "totem", "mpv",
    "audacious", "clementine", "transmission-gtk", "deluge-gtk", "qbittorrent", "remmina",
    "gnome-calculator", "xarchiver", "catfish", "font-manager", "gparted", "synaptic", "xpad",
    "evince", "atril", "okular", "zathura", "libreoffice", "libreoffice-writer",
    "libreoffice-calc", "libreoffice-impress", "abiword", "gnumeric", "transmission",
)

/** Best-effort mapping from a Debian package / executable to the store chips. */
internal fun appCategory(pkg: String, bin: String = pkg): AppCategory {
    val names = listOf(bin, pkg).map { it.substringAfterLast('/').lowercase() }
    fun any(set: Set<String>) = names.any { it in set }
    fun prefix(vararg starts: String) = names.any { name -> starts.any { name.startsWith(it) } }
    return when {
        any(browsers) || prefix("firefox", "chromium", "epiphany", "midori", "qutebrowser") -> AppCategory.BROWSERS
        any(editors) || prefix("mousepad", "gedit", "kate", "neovim", "vim", "emacs", "geany", "code") -> AppCategory.EDITORS
        any(graphics) || prefix("gimp", "inkscape", "blender", "krita", "imagemagick", "gnome-screenshot") -> AppCategory.GRAPHICS
        any(terminals) || prefix("xterm", "terminator", "tilix", "kitty", "alacritty") -> AppCategory.TERMINAL
        any(devTools) || prefix("git", "python", "node", "gcc", "clang", "cmake", "gdb", "sqlite", "wireshark") -> AppCategory.DEV_TOOLS
        any(utilities) || prefix("galculator", "xclock", "vlc", "libreoffice", "file-roller", "transmission", "evince", "okular") -> AppCategory.UTILITIES
        else -> AppCategory.ALL
    }
}

internal fun LinuxApp.category(): AppCategory = appCategory(pkg, bin)
