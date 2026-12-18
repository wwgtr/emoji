package com.wwgtr.emoji

/**
 * All the font/emoji logic. Nothing here is magic: each method is a sequence of
 * shell commands run through Shizuku, every one of them recorded in [OperationLog]
 * together with its full output and exit code. The point is to SEE exactly how a
 * Tecno/HiOS device reacts to each approach, and which one (if any) actually moves
 * the emoji font.
 */
object EmojiEngine {

    const val TMP_TTF = "/data/local/tmp/wwgtr_emoji.ttf"
    const val BACKUP_DIR = "/data/local/tmp/wwgtr_emoji_backup"

    // The usual emoji font file names across AOSP / OEM builds.
    private val EMOJI_FONT_NAMES = listOf(
        "NotoColorEmoji.ttf",
        "NotoColorEmojiFlags.ttf",
        "NotoColorEmojiLegacy.ttf",
        "SamsungColorEmoji.ttf"
    )

    private suspend fun run(cmd: String, note: String = "", timeout: Int = 20000) =
        ShizukuManager.exec(cmd, timeout, note)

    private fun section(title: String) = OperationLog.add(LogLevel.INFO, "===== $title =====", "")

    /** Read-only sweep so we understand the device's font system before touching it. */
    suspend fun diagnose() {
        section("DIAGNOSTICS START")

        run("id; echo '---'; getprop ro.build.version.release; getprop ro.build.version.sdk",
            note = "who am I + Android version")
        run("getprop ro.product.manufacturer; getprop ro.product.brand; " +
            "getprop ro.product.model; getprop ro.build.version.incremental",
            note = "device identity")
        run("getprop | grep -iE 'hios|xos|itel|transsion|font|emoji|theme' | head -n 80",
            note = "vendor + font/theme related props (Tecno = Transsion/HiOS)")

        section("FONT DIRECTORIES")
        run("ls -la /system/fonts/ | grep -iE 'emoji' ; echo '--- product ---'; " +
            "ls -la /product/fonts/ 2>/dev/null | grep -iE 'emoji'; echo '--- system_ext ---'; " +
            "ls -la /system_ext/fonts/ 2>/dev/null | grep -iE 'emoji'",
            note = "where emoji fonts physically live")
        for (name in EMOJI_FONT_NAMES) {
            run("for d in /system/fonts /product/fonts /system_ext/fonts; do " +
                "f=\$d/$name; if [ -f \$f ]; then ls -la \$f; fi; done",
                note = "locate $name")
        }
        run("ls -la /data/fonts/ 2>/dev/null; echo '--- updatable font dir ---'; " +
            "ls -la /data/system/fonts/ 2>/dev/null",
            note = "Android 12+ updatable-font storage")

        section("FONT CONFIG")
        run("grep -i emoji /system/etc/fonts.xml 2>/dev/null | head -n 40; echo '--- customization ---'; " +
            "ls -la /system/etc/fonts_customization.xml /product/etc/fonts_customization.xml 2>/dev/null",
            note = "font fallback config mentioning emoji")

        section("UPDATABLE FONT SERVICE (Android 12+)")
        run("cmd font status 2>&1", note = "FontManager current state (empty list = nothing updated yet)")
        run("cmd font 2>&1 | head -n 30", note = "cmd font usage / available subcommands")

        section("VENDOR THEME / FONT PACKAGES")
        run("pm list packages 2>/dev/null | grep -iE 'theme|font|transsion|hios|xos|style|personal' ",
            note = "candidate packages that may own the font/emoji feature")
        run("pm list packages -s 2>/dev/null | grep -iE 'theme|font' ",
            note = "system packages for theme/font")

        section("FILESYSTEM MOUNTS")
        run("mount 2>/dev/null | grep -iE ' /system| /product| /system_ext| / ' | head -n 20",
            note = "are system partitions read-only? (ro = needs root+remount to overwrite)")
        run("getenforce 2>&1", note = "SELinux mode")

        section("DIAGNOSTICS END")
        OperationLog.add(LogLevel.INFO, "diagnostics finished",
            "Read the entries above: they show which emoji files exist, whether the " +
            "FontManager accepts updates, and whether /system is writable. That tells us " +
            "which Apply method has a chance on this specific device.")
    }

    /**
     * Method A — Android 12+ updatable font (no root). The FontManager verifies a
     * PKCS7 signature chaining to a system cert, so an arbitrary emoji font is
     * normally REJECTED. We still try it and log the exact error, because that
     * rejection is itself the answer to "why can't I just swap the emoji font".
     */
    suspend fun applyUpdatableFont(localTtfPath: String): Boolean {
        section("APPLY: updatable font (cmd font update)")
        val pushed = ShizukuManager.pushFile(localTtfPath, TMP_TTF, 420)
        if (pushed < 0) {
            OperationLog.add(LogLevel.ERROR, "apply aborted", "could not stage the font file")
            return false
        }
        run("ls -la $TMP_TTF; echo '--- sanity: is it a font? ---'; " +
            "head -c 4 $TMP_TTF | xxd 2>/dev/null || head -c 4 $TMP_TTF | od -An -tx1",
            note = "staged font header (ttf/otf magic)")
        // Without a matching signature file this fails on purpose; the log shows why.
        val r1 = run("cmd font update $TMP_TTF ${TMP_TTF}.sig 2>&1",
            note = "attempt signed update (will fail without a valid OEM signature)")
        val r2 = run("cmd font update $TMP_TTF 2>&1",
            note = "attempt update without signature arg (shows the required format)")
        run("cmd font status 2>&1", note = "FontManager state after the attempt")
        val success = r1.ok || r2.ok
        OperationLog.add(
            if (success) LogLevel.INFO else LogLevel.WARN,
            "updatable-font result",
            if (success) "FontManager accepted the update. Reboot or restart apps to see it."
            else "Rejected (expected on locked OEM builds). This confirms the updatable-font " +
                "path requires an OEM-signed font. Try the system-replace method if Shizuku runs as root."
        )
        return success
    }

    /**
     * Method B — overwrite the physical emoji font in /system (or /product). This
     * is the classic method and needs ROOT (Shizuku started as root). With a plain
     * shell uid the remount fails and the log will say so. We back up every file we
     * touch first, so [restoreBackup] can undo it.
     */
    suspend fun applySystemReplace(localTtfPath: String): Boolean {
        section("APPLY: system font replace (needs root)")

        val who = run("id -u", note = "privilege check (0 = root)")
        val isRoot = who.stdout.trim() == "0"
        if (!isRoot) {
            OperationLog.add(LogLevel.WARN, "not root",
                "Shizuku is running as shell (uid ${who.stdout.trim()}), which cannot write to " +
                "/system or /product. Full emoji replacement needs Shizuku started as ROOT. " +
                "Proceeding anyway so the log shows exactly where it stops.")
        }

        val pushed = ShizukuManager.pushFile(localTtfPath, TMP_TTF, 420)
        if (pushed < 0) return false

        run("mkdir -p $BACKUP_DIR", note = "create backup dir")

        // Find every emoji font on the device and back each one up.
        val find = run(
            "for d in /system/fonts /product/fonts /system_ext/fonts; do " +
            "for n in ${EMOJI_FONT_NAMES.joinToString(" ")}; do " +
            "f=\$d/\$n; [ -f \$f ] && echo \$f; done; done",
            note = "enumerate existing emoji font files to replace")
        val targets = find.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }

        if (targets.isEmpty()) {
            OperationLog.add(LogLevel.WARN, "no emoji font found",
                "None of the known emoji font names exist in the scanned dirs. Check the " +
                "DIAGNOSTICS output for the real file name on this device and tell me so I can add it.")
            return false
        }

        run("mount -o rw,remount /system 2>&1; mount -o rw,remount / 2>&1; " +
            "mount -o rw,remount /product 2>&1; mount -o rw,remount /system_ext 2>&1",
            note = "remount system partitions read-write (root only)")

        var allOk = true
        for (t in targets) {
            val safeName = t.replace("/", "_")
            run("cp -a $t $BACKUP_DIR/$safeName 2>&1", note = "backup $t")
            val cp = run("cp -f $TMP_TTF $t 2>&1 && echo COPIED", note = "overwrite $t with new emoji font")
            run("chmod 644 $t 2>&1; chown root:root $t 2>&1; " +
                "ls -Z $t 2>/dev/null; restorecon $t 2>&1", note = "fix perms + SELinux label on $t")
            if (!cp.stdout.contains("COPIED")) allOk = false
        }

        run("mount -o ro,remount /system 2>&1; mount -o ro,remount /product 2>&1; " +
            "mount -o ro,remount /system_ext 2>&1", note = "remount read-only again")

        OperationLog.add(
            if (allOk) LogLevel.INFO else LogLevel.WARN,
            "system-replace result",
            if (allOk) "Replaced ${targets.size} font file(s). REBOOT to load the new emoji. " +
                "Backup is in $BACKUP_DIR — use Restore if anything looks wrong."
            else "One or more copies failed (almost certainly because Shizuku is not root / " +
                "the partition stayed read-only). See the stderr lines above. Backup kept in $BACKUP_DIR."
        )
        return allOk
    }

    /** Undo [applySystemReplace] using the backups. */
    suspend fun restoreBackup(): Boolean {
        section("RESTORE: original emoji fonts")
        val list = run("ls -la $BACKUP_DIR 2>&1", note = "list backups")
        if (list.stdout.contains("No such file")) {
            OperationLog.add(LogLevel.WARN, "nothing to restore", "no backup dir at $BACKUP_DIR")
            return false
        }
        run("mount -o rw,remount /system 2>&1; mount -o rw,remount /product 2>&1; " +
            "mount -o rw,remount /system_ext 2>&1", note = "remount rw for restore")
        val r = run(
            "cd $BACKUP_DIR || exit 1; for b in *; do " +
            "orig=\$(echo \$b | sed 's#_#/#g'); " +
            "cp -f \$b \$orig 2>&1 && chmod 644 \$orig && restorecon \$orig 2>&1 && echo RESTORED:\$orig; done",
            note = "copy each backup back to its original path")
        run("mount -o ro,remount /system 2>&1; mount -o ro,remount /product 2>&1", note = "remount ro")
        val ok = r.stdout.contains("RESTORED:")
        OperationLog.add(if (ok) LogLevel.INFO else LogLevel.WARN, "restore result",
            if (ok) "Originals restored. Reboot to apply." else "Restore may have failed (not root?).")
        return ok
    }

    suspend fun reboot() {
        section("REBOOT")
        OperationLog.add(LogLevel.WARN, "rebooting device", "requested by user to apply font changes")
        run("svc power reboot 2>&1 || reboot 2>&1", note = "reboot now", timeout = 5000)
    }
}
