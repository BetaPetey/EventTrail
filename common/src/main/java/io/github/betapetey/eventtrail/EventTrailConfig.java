package io.github.betapetey.eventtrail;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.github.betapetey.eventtrail.ConfigSetting.Care;
import io.github.betapetey.eventtrail.ConfigSetting.Switch;
import io.github.betapetey.eventtrail.ConfigSetting.Text;
import io.github.betapetey.eventtrail.ConfigSetting.WholeNumber;
import io.github.betapetey.eventtrail.security.PemCertificateBundle;
import io.github.betapetey.eventtrail.util.EventTrailDiagnostics;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** EventTrail server configuration and validation. */
public class EventTrailConfig {
    private static final Logger LOGGER = LogManager.getLogger("eventtrail");
    static final String CONFIG_FILE_NAME = "eventtrail-server.properties";
    public static final int MAX_EXTERNAL_SERVER_ID_LENGTH = 64;
    public static final int DEFAULT_LOOKUP_MAX_DAYS_WITHOUT_EXTENDED_PERMISSION = 0;
    public static final int MAX_LOOKUP_DAYS_WITHOUT_EXTENDED_PERMISSION = 36500;
    public static final String SQLITE_SYNCHRONOUS_KEY = "database.sqlite.synchronous";
    /**
     * Optional permission-source setting. It is not written into the file
     * unless an administrator adds it; an absent key means {@code auto}.
     */
    public static final String PERMISSIONS_SOURCE_KEY = "permissions.source";
    /** Operator level the operator check needs for every EventTrail permission. */
    public static final String OPERATOR_LEVEL_SETTING = "permissions.operatorLevel";
    public static final int DEFAULT_OPERATOR_LEVEL = 3;
    /**
     * A setting earlier builds read, the operator level for purge. Purge now runs only from the server console or
     * RCON, so the setting does nothing: it is never read, any value is accepted, a file that has it keeps it as an
     * unrecognized setting, and each start with it logs one warning.
     */
    static final String REMOVED_PURGE_OPERATOR_LEVEL_SETTING = "permissions.purgeOperatorLevel";
    /** The lowest operator level the setting accepts: level 0 would let every player in. */
    public static final int MIN_OPERATOR_LEVEL = 1;
    /** Minecraft's highest operator level. */
    public static final int MAX_OPERATOR_LEVEL = 4;

    /** SQLite committed-transaction durability; neither mode persists the in-memory queue. */
    public enum SQLiteSynchronousMode { FULL, NORMAL }

    private static volatile SQLiteSynchronousMode sqliteSynchronous = SQLiteSynchronousMode.FULL;
    private static volatile String permissionsSource;

    /** Every setting below, in the order of the file. The helpers under them fill it, so none can be forgotten. */
    private static final List<ConfigSetting> SETTINGS = new ArrayList<>();

    /** Days of history that are kept; 0 keeps everything. */
    public static final WholeNumber RETENTION_DAYS =
            number("retention.days", 90, 0, 36500, Care.DECIDES_DELETION);
    public static final Switch RECLAIM = onOff("retention.reclaim.enabled", true);

    public static final WholeNumber INSPECT_PAGE_SIZE = number("inspect.pageSize", 5, 1, 50, Care.FORGIVING);
    public static final WholeNumber LOOKUP_MAX_RADIUS =
            number("lookup.maxRadiusBlocks", 500, 1, 10000, Care.FORGIVING);
    /** Days a player without the extended permission can look back; 0 means no limit. */
    public static final WholeNumber LOOKUP_MAX_DAYS = number(
            "lookup.maxDaysWithoutExtendedPermission", DEFAULT_LOOKUP_MAX_DAYS_WITHOUT_EXTENDED_PERMISSION,
            0, MAX_LOOKUP_DAYS_WITHOUT_EXTENDED_PERMISSION, Care.EXACT);
    public static final WholeNumber OPERATOR_LEVEL = number(
            OPERATOR_LEVEL_SETTING, DEFAULT_OPERATOR_LEVEL, MIN_OPERATOR_LEVEL, MAX_OPERATOR_LEVEL, Care.EXACT);

    public static final Switch RECORD_MULTI_PLACE = onOff("recording.blocks.multiPlace.enabled", true);
    public static final Switch RECORD_EXPLOSIONS = onOff("recording.blocks.explosions.enabled", true);
    public static final Switch RECORD_CONTAINER_ACCESS = onOff("recording.containers.access.enabled", true);
    public static final Switch RECORD_DEPOSITS = onOff("recording.containers.deposits.enabled", true);
    public static final Switch RECORD_WITHDRAWALS = onOff("recording.containers.withdrawals.enabled", true);
    public static final Switch RECORD_KILLS = onOff("recording.entities.kills.enabled", true);
    public static final Switch RECORD_DEATHS = onOff("recording.players.deaths.enabled", true);
    public static final Switch RECORD_DROPS = onOff("recording.items.drops.enabled", true);
    public static final Switch RECORD_PICKUPS = onOff("recording.items.pickups.enabled", true);
    public static final Switch RECORD_USES = onOff("recording.items.uses.enabled", true);

    public static final Text BACKEND = text("database.backend", "sqlite", EventTrailConfig::normalizeBackend);
    public static final Text SERVER_ID = text("database.serverId", "");
    public static final WholeNumber POOL_SIZE = number("database.poolSize", 10, 1, 50, Care.FORGIVING);
    public static final WholeNumber CONNECTION_TIMEOUT_MS =
            number("database.connectionTimeoutMs", 10000, 1000, 60000, Care.FORGIVING);
    public static final WholeNumber QUERY_TIMEOUT_SECONDS =
            number("database.queryTimeoutSeconds", 30, 1, 300, Care.FORGIVING);
    public static final Switch SPOOL = onOff("database.spool.enabled", true);
    public static final WholeNumber SPOOL_MAX_MEGABYTES =
            number("database.spool.maxMegabytes", 512, 64, 65536, Care.FORGIVING);

    public static final Text MYSQL_HOST = text("database.mysql.host", "127.0.0.1");
    public static final WholeNumber MYSQL_PORT = number("database.mysql.port", 3306, 1, 65535, Care.FORGIVING);
    public static final Text MYSQL_DATABASE = text("database.mysql.database", "eventtrail");
    public static final Text MYSQL_USERNAME = text("database.mysql.username", "eventtrail");
    public static final Text MYSQL_PASSWORD = password("database.mysql.password");
    public static final Switch MYSQL_SSL = onOff("database.mysql.ssl", false);
    public static final Text MYSQL_SSL_CA_FILE = text("database.mysql.sslCaFile", "");

    public static final Text POSTGRESQL_HOST = text("database.postgresql.host", "127.0.0.1");
    public static final WholeNumber POSTGRESQL_PORT =
            number("database.postgresql.port", 5432, 1, 65535, Care.FORGIVING);
    public static final Text POSTGRESQL_DATABASE = text("database.postgresql.database", "eventtrail");
    public static final Text POSTGRESQL_USERNAME = text("database.postgresql.username", "eventtrail");
    public static final Text POSTGRESQL_PASSWORD = password("database.postgresql.password");
    public static final Switch POSTGRESQL_SSL = onOff("database.postgresql.ssl", false);
    public static final Text POSTGRESQL_SSL_CA_FILE = text("database.postgresql.sslCaFile", "");

    /** The file the values in force came from; null before the first good start. The only place that knows it. */
    private static volatile Path settingsFile;
    private static Path mysqlSslCaPath;
    private static Path postgresqlSslCaPath;

    /**
     * Reads the settings file, lets its values count, and writes back what's missing in it. No file means every
     * default. Called once, on the thread that loads the mod, before anything else of EventTrail runs.
     *
     * @throws EventTrailConfigException when the server mustn't start with this file. The file is unchanged then.
     */
    public static void readSettings(Path file) {
        readSettings(file, Files::move, LOGGER::warn);
    }

    static synchronized void readSettings(Path file, EventTrailConfigFileIO.MoveExecutor mover, Consumer<String> log) {
        List<String> warnings = new ArrayList<>();
        byte[] original = contents(file);
        Properties found = parse(original, warnings::add);

        // Whatever can stop the start comes first. Up to the next comment, nothing in force changes.
        refuseTextWithAnotherSettingInIt(original, found);
        String backend = normalizeBackend(found.getProperty(BACKEND.key()));
        SQLiteSynchronousMode synchronous = parseSQLiteSynchronousMode(
                found.getProperty(SQLITE_SYNCHRONOUS_KEY, SQLiteSynchronousMode.FULL.name()));
        ValidatedTlsFiles certificates = validateActiveTlsSettings(file, found, backend);
        if (isExternalBackend(backend)) refuseServerIdThatCantBeReadForSure(original, found);
        if (isExternalBackend(backend)) refuseDatabaseThatCantBeReadForSure(original, found, backend);
        Properties checked = new Properties();
        checked.putAll(found);
        checked.setProperty(SERVER_ID.key(),
                normalizeServerIdForBackend(backend, found.getProperty(SERVER_ID.key())));
        List<Runnable> newValues = new ArrayList<>();
        for (ConfigSetting setting : SETTINGS) {
            newValues.add(setting.prepare(checked.getProperty(setting.key()), warnings::add));
        }

        // From here on the new values count, all of them.
        newValues.forEach(Runnable::run);
        sqliteSynchronous = synchronous;
        permissionsSource = found.getProperty(PERMISSIONS_SOURCE_KEY);
        mysqlSslCaPath = certificates.mysqlCaFile();
        postgresqlSslCaPath = certificates.postgresqlCaFile();
        settingsFile = file;
        warnings.forEach(log);

        updateSettingsFile(file, original, found, mover, log);
        operatorLevelWarnings(OPERATOR_LEVEL.get()).forEach(log);
        removedSettingWarnings(found).forEach(log);
    }

    /** Sets the operator level after it has been checked; a level outside the limits is refused even then. */
    public static void setOperatorLevel(int level) {
        OPERATOR_LEVEL.set(level);
    }

    /** What an on/off setting in this table would mean, without setting anything. */
    static boolean switchMeaning(Properties table, String key, boolean defaultValue, Consumer<String> warnings) {
        return Switch.meaningOf(key, table.getProperty(key), defaultValue, warnings);
    }

    /** The file's bytes, or null when there is no file. */
    private static byte[] contents(Path file) {
        try {
            if (!EventTrailConfigFileIO.exists(file)) return null;
            try (InputStream in = EventTrailConfigFileIO.newInputStream(file)) {
                return in.readAllBytes();
            }
        } catch (IOException | RuntimeException unreadable) {
            throw configFailure("read", unreadable);
        }
    }

    private static Properties parse(byte[] contents, Consumer<String> warnings) {
        Properties table = EventTrailConfigInput.inputProperties();
        if (contents == null) return table;
        String text = EventTrailConfigText.read(contents, () -> warnings.accept(CONFIG_FILE_NAME
                + " starts with an invisible mark that some editors write. EventTrail leaves it out, so the first "
                + "line counts now."));
        try {
            table.load(new StringReader(text));
            return table;
        } catch (IOException | IllegalArgumentException broken) {
            throw configFailure("read", broken);
        }
    }

    /**
     * The start-up warning for an operator level set below its default of 3, or none. Such a level is accepted,
     * but the operator check then lets in operators the default would keep out.
     */
    static List<String> operatorLevelWarnings(int operatorLevel) {
        List<String> warnings = new ArrayList<>(1);
        if (operatorLevel < DEFAULT_OPERATOR_LEVEL) {
            warnings.add(OPERATOR_LEVEL_SETTING + " is " + operatorLevel + ", below its default of "
                    + DEFAULT_OPERATOR_LEVEL + ": when the operator check decides, operators of level "
                    + operatorLevel + " or higher can use EventTrail.");
        }
        return List.copyOf(warnings);
    }

    /**
     * One start-up warning for each removed setting the file still has, whatever its value; empty when it has
     * none. The setting itself stays in the file, unread, with the other unrecognized settings.
     */
    static List<String> removedSettingWarnings(Properties props) {
        if (props == null || props.getProperty(REMOVED_PURGE_OPERATOR_LEVEL_SETTING) == null) return List.of();
        return List.of(REMOVED_PURGE_OPERATOR_LEVEL_SETTING + " no longer does anything: /eventtrail purge and "
                + "/eventtrail purge shrink run only from the server console or RCON, never for a player. You can "
                + "delete the line from " + CONFIG_FILE_NAME + ".");
    }

    /** The folder the settings file lies in; null before the first good start. */
    public static Path configFolder() {
        Path file = settingsFile;
        return file == null ? null : file.toAbsolutePath().normalize().getParent();
    }

    public static String mysqlSslCaFileForConnection() {
        return mysqlSslCaPath == null ? null : mysqlSslCaPath.toString();
    }

    /** Permission for future automatic reclaim work; does not alter retention or SQLite layout. */
    public static boolean reclaimEnabled() {
        return RECLAIM.get();
    }

    /**
     * The raw {@value #PERMISSIONS_SOURCE_KEY} value as loaded at start-up, or
     * null when the key is absent. It is deliberately not validated here: the
     * permission selection at server start matches it case-insensitively after
     * trimming, and an unknown value uses the operator check with a warning
     * instead of stopping the server.
     */
    public static String permissionsSourceSetting() {
        return permissionsSource;
    }

    /** Captured once by each SQLite storage lifetime; external backends do not apply it. */
    public static SQLiteSynchronousMode sqliteSynchronousMode() {
        return sqliteSynchronous;
    }

    public static SQLiteSynchronousMode parseSQLiteSynchronousMode(String value) {
        String normalized = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "FULL" -> SQLiteSynchronousMode.FULL;
            case "NORMAL" -> SQLiteSynchronousMode.NORMAL;
            default -> throw new EventTrailConfigException(
                    SQLITE_SYNCHRONOUS_KEY + " must be FULL or NORMAL; invalid values are not defaulted.");
        };
    }

    public static String postgresqlSslCaFileForConnection() {
        return postgresqlSslCaPath == null ? null : postgresqlSslCaPath.toString();
    }

    private static ValidatedTlsFiles validateActiveTlsSettings(
            Path config, Properties properties, String backend) {
        return switch (backend) {
            case "mysql" -> new ValidatedTlsFiles(
                    validateTlsSettings(
                            config, properties, MYSQL_SSL.key(), MYSQL_SSL.defaultValue(),
                            MYSQL_SSL_CA_FILE.key(), true),
                    null);
            case "postgresql" -> new ValidatedTlsFiles(
                    null,
                    validateTlsSettings(
                            config, properties, POSTGRESQL_SSL.key(), POSTGRESQL_SSL.defaultValue(),
                            POSTGRESQL_SSL_CA_FILE.key(), false));
            default -> new ValidatedTlsFiles(null, null);
        };
    }

    private static Path validateTlsSettings(
            Path config,
            Properties properties,
            String sslKey,
            boolean sslDefault,
            String caFileKey,
            boolean requireCaFile) {
        boolean enabled = parseStrictTlsBoolean(properties, sslKey, sslDefault);
        String configuredCaFile = properties.getProperty(caFileKey, "").trim();
        if (!enabled && !configuredCaFile.isEmpty()) {
            throw new EventTrailConfigException(
                    caFileKey + " cannot be set while " + sslKey + " is false.");
        }
        if (enabled && requireCaFile && configuredCaFile.isEmpty()) {
            throw new EventTrailConfigException(
                    caFileKey + " must be set while " + sslKey + " is true.");
        }
        if (!enabled || configuredCaFile.isEmpty()) return null;

        Path certificateFile;
        try {
            certificateFile = Path.of(configuredCaFile);
            if (!certificateFile.isAbsolute()) {
                Path configDirectory = config.toAbsolutePath().normalize().getParent();
                if (configDirectory == null) throw new IllegalArgumentException("Missing config directory");
                certificateFile = configDirectory.resolve(certificateFile);
            }
            certificateFile = certificateFile.toAbsolutePath().normalize();
            PemCertificateBundle.read(certificateFile);
            return certificateFile;
        } catch (Exception failure) {
            throw new EventTrailConfigException(
                    caFileKey + " must identify a readable PEM X.509 certificate file.");
        }
    }

    private static boolean parseStrictTlsBoolean(
            Properties properties, String key, boolean defaultValue) {
        String raw = properties.getProperty(key);
        if (raw == null) return defaultValue;
        String normalized = raw.trim();
        if ("true".equalsIgnoreCase(normalized)) return true;
        if ("false".equalsIgnoreCase(normalized)) return false;
        throw new EventTrailConfigException(key + " must be exactly true or false.");
    }

    private record ValidatedTlsFiles(Path mysqlCaFile, Path postgresqlCaFile) {}

    /**
     * Writes the values in force to the file again. Settings that somebody has added to the file since are kept.
     * Does nothing when no file has been read yet.
     */
    public static void writeSettings() {
        writeSettings(settingsFile, Files::move);
    }

    static synchronized void writeSettings(Path file, EventTrailConfigFileIO.MoveExecutor mover) {
        if (file == null) return;
        byte[] present = contents(file);
        updateSettingsFile(file, present, parse(present, ignored -> {}), mover, LOGGER::warn);
    }

    /**
     * Leaves the file alone when it already says what's in force, whatever its layout. Only a letter that isn't written
     * as an escape is mended once. That's a precaution, so the server starts without it when the file can't be
     * written, for example because it's read-only. A setting that's missing or changes has to get into the file.
     *
     * <p>While it can't be read for sure where entries go, with any of the databases, the file stays as it is. Written back,
     * misread letters would look as if somebody had typed them, and nothing could refuse them after a change of the database.
     */
    private static void updateSettingsFile(Path file, byte[] original, Properties found,
                              EventTrailConfigFileIO.MoveExecutor mover, Consumer<String> log) {
        Properties wanted = new Properties();
        wanted.putAll(found);
        for (ConfigSetting setting : SETTINGS) wanted.setProperty(setting.key(), setting.text());
        wanted.setProperty(SQLITE_SYNCHRONOUS_KEY, sqliteSynchronous.name());
        boolean sameSettings = original != null && wanted.equals(found);
        List<String> unsure = notReadForSure(original, found);
        try {
            if (!unsure.isEmpty()) {
                EventTrailConfigFileIO.hardenExistingPermissions(file);
                log.accept(CONFIG_FILE_NAME + " isn't saved as UTF-8, so a letter in " + String.join(", ", unsure) + " can't be read "
                        + "for sure. EventTrail leaves the file as it is. Save it as UTF-8, or write such letters as \\u and "
                        + "four digits. Then check that the names in it are still right.");
                return;
            }
            boolean lettersToMend = original != null && hasUnescapedLetters(original, found);
            if (sameSettings && !lettersToMend) {
                EventTrailConfigFileIO.hardenExistingPermissions(file);
                return;
            }
            try {
                EventTrailConfigFormatter.writeCanonical(file, wanted, (source, target, options) -> {
                    // Compared at the last moment, right before the swap, so an edit is lost as rarely as possible.
                    if (!Arrays.equals(original, contents(file))) throw editedMeanwhile();
                    return mover.move(source, target, options);
                });
                if (lettersToMend) {
                    log.accept(CONFIG_FILE_NAME + " had letters outside plain English. They're written as escapes such as "
                            + "\\u00fc now." + aboutTheLogin(original, found) + serversName(original, found));
                }
            } catch (IOException | RuntimeException unwritten) {
                if (!sameSettings) throw unwritten;
                EventTrailConfigFileIO.hardenExistingPermissions(file);
                log.accept(CONFIG_FILE_NAME + " has a letter that isn't plain English, and EventTrail couldn't rewrite "
                        + "it as an escape such as \\u00fc (" + EventTrailDiagnostics.safeFailureSummary(unwritten)
                        + "). The server starts anyway, and every setting counts as it was read; a change made since then "
                        + "counts from the next start. Until the file can be written, don't save it in another encoding, "
                        + "or that letter could change."
                        + serversName(original, found));
            }
        } catch (EventTrailConfigException refusal) {
            throw refusal;
        } catch (IOException | RuntimeException unwritten) {
            throw configFailure("save", unwritten);
        }
    }

    /** What to do about the login, only if the user name or the password of the database in use held such a letter. */
    private static String aboutTheLogin(byte[] contents, Properties found) {
        boolean mysql = BACKEND.get().equals("mysql");
        if (!isExternalBackend(BACKEND.get())
                || !hasARawLetter(contents, found, (mysql ? MYSQL_USERNAME : POSTGRESQL_USERNAME).key())
                && !hasARawLetter(contents, found, (mysql ? MYSQL_PASSWORD : POSTGRESQL_PASSWORD).key())) return "";
        return EventTrailConfigText.isUtf8(contents)
                ? " If the database refuses the login, set the user name and the password again, here and on the database: "
                        + "earlier builds read such letters as others."
                : " If the database refuses the login, type the user name and the password again: in a file from an older "
                        + "editor, such letters can have been read as others.";
    }

    /**
     * A sentence about which shared database this server uses and what it's called there, or nothing if there's nothing
     * to say. Older versions read such a letter as others. So the server can have the name of another one now, or use
     * another one's database, without anybody having changed a setting, and each would then find and delete the other's
     * entries. The two names are all it says: no address, no user, no password.
     */
    private static String serversName(byte[] contents, Properties found) {
        if (!isExternalBackend(BACKEND.get())) return "";
        Text database = BACKEND.get().equals("mysql") ? MYSQL_DATABASE : POSTGRESQL_DATABASE;
        if (!serverIdHasARawLetter(contents, found) && !hasARawLetter(contents, found, database.key())) return "";
        return " On the database \"" + EventTrailDiagnostics.sanitizeLogValue(database.get(), MAX_EXTERNAL_SERVER_ID_LENGTH)
                + "\", this server is called \""
                + EventTrailDiagnostics.sanitizeLogValue(SERVER_ID.get(), MAX_EXTERNAL_SERVER_ID_LENGTH)
                + "\" now. Every server on one database needs a database.serverId of its own.";
    }

    /**
     * Whether a name or a value holds a letter outside plain English as it is, not as an escape. Such a letter reads
     * differently once somebody adds a line in another encoding, and a server ID with it would become another one.
     * Comments don't count, also one behind the mark, although that one reads like a setting.
     */
    private static boolean hasUnescapedLetters(byte[] contents, Properties found) throws IOException {
        return !withoutRawLetters(contents).equals(found);
    }

    /**
     * In such a file, a line that ends with a backslash goes on in the next one. If a setting stands there, it becomes part of
     * the text before it, and both would count wrongly. What stands in the text's own line can hold any name. The passwords
     * aren't looked at.
     */
    private static void refuseTextWithAnotherSettingInIt(byte[] contents, Properties found) {
        if (contents == null) return;
        List<String> texts = new ArrayList<>(List.of(SQLITE_SYNCHRONOUS_KEY, PERMISSIONS_SOURCE_KEY));
        List<String> all = new ArrayList<>(List.of(SQLITE_SYNCHRONOUS_KEY, PERMISSIONS_SOURCE_KEY, REMOVED_PURGE_OPERATOR_LEVEL_SETTING));
        for (ConfigSetting setting : SETTINGS) {
            all.add(setting.key());
            if (setting instanceof Text && setting != MYSQL_PASSWORD && setting != POSTGRESQL_PASSWORD) texts.add(setting.key());
        }
        // Behind a setting's name comes =, : or a space, that's how Java reads such a file.
        Pattern aSetting = Pattern.compile(
                "(?:" + all.stream().map(Pattern::quote).collect(Collectors.joining("|")) + ")(?:[ \\t\\f=:]|\\z)");
        Properties byItself = eachLineByItself(contents);
        for (String key : texts) {
            String text = found.getProperty(key, ""), ownLine = byItself.getProperty(key, "");
            if (!goesOnInASetting(text, ownLine, aSetting) && !holdsAPassword(text, !text.equals(ownLine), found)) continue;
            throw new EventTrailConfigException(key + " holds another setting. Maybe its line ends with a backslash, or a line break "
                    + "is missing. Give each setting its own line. EventTrail won't start until then. " + CONFIG_FILE_NAME
                    + " was left unchanged.");
        }
    }

    /**
     * Whether a password's line seems to be in this text: the text names its setting, and either it goes on in a later line,
     * or the file has no line of its own for that password. An empty one counts as none if the database is in use.
     */
    private static boolean holdsAPassword(String text, boolean goesOn, Properties found) {
        String inUse = "database." + found.getProperty(BACKEND.key(), "").trim().toLowerCase(Locale.ROOT) + ".password";
        return Stream.of(MYSQL_PASSWORD.key(), POSTGRESQL_PASSWORD.key())
                .filter(key -> goesOn || found.getProperty(key) == null || key.equals(inUse) && found.getProperty(key).isEmpty())
                .anyMatch(key -> Pattern.compile(Pattern.quote(key) + "[ \\t\\f=:]").matcher(text).find());
    }

    /** Whether a setting's name, with what stands behind it, reaches into the part that came from a later line. */
    private static boolean goesOnInASetting(String text, String ownLine, Pattern aSetting) {
        if (text.equals(ownLine)) return false;
        int same = 0;
        while (same < Math.min(text.length(), ownLine.length()) && text.charAt(same) == ownLine.charAt(same)) same++;
        Matcher name = aSetting.matcher(text);
        while (name.find()) {
            if (name.end() > same) return true;
        }
        return false;
    }

    /** What the file would say if no line went on in the next one. */
    private static Properties eachLineByItself(byte[] contents) {
        Properties table = new Properties();
        EventTrailConfigText.read(contents, () -> {}).lines().forEach(line -> {
            try {
                table.load(new StringReader(line));
            } catch (IOException | IllegalArgumentException onlyPartOfALine) {
                // An escape that ends in the next line. Without a text of its own, everything in it came from a later line.
            }
        });
        return table;
    }

    /** Whether the server's ID holds a letter outside plain English as it is, not as an escape. */
    private static boolean serverIdHasARawLetter(byte[] contents, Properties found) {
        return hasARawLetter(contents, found, SERVER_ID.key());
    }

    private static boolean hasARawLetter(byte[] contents, Properties found, String key) {
        try {
            return !Objects.equals(withoutRawLetters(contents).getProperty(key), found.getProperty(key));
        } catch (IOException | IllegalArgumentException broken) {
            throw configFailure("read", broken);
        }
    }

    /**
     * Servers that share a database are told apart by this ID alone. In a file that isn't UTF-8, nobody can say which
     * letter a byte stands for, so two different IDs could be read as the same one, and each server would then find and
     * delete the other's entries. An escape means the same in every file.
     */
    private static void refuseServerIdThatCantBeReadForSure(byte[] contents, Properties found) {
        if (contents == null || EventTrailConfigText.isUtf8(contents) || !serverIdHasARawLetter(contents, found)) return;
        throw new EventTrailConfigException("database.serverId holds a letter that can't be read for sure, because this file "
                + "isn't saved as UTF-8. Save it as UTF-8, or write that letter as \\u and four digits. Then check that the "
                + "names in it are still right. Make sure that no "
                + "other server on this database uses the same database.serverId. " + CONFIG_FILE_NAME
                + " was left unchanged.");
    }

    /** The settings that decide where entries go, with any of the databases, and hold a letter that can't be read for sure. */
    private static List<String> notReadForSure(byte[] contents, Properties found) {
        if (contents == null || EventTrailConfigText.isUtf8(contents)) return List.of();
        return Stream.of(SERVER_ID, MYSQL_DATABASE, MYSQL_HOST, POSTGRESQL_DATABASE, POSTGRESQL_HOST).map(Text::key)
                .filter(key -> hasARawLetter(contents, found, key)).toList();
    }

    /**
     * The same for the name and the address of the database in use. Read wrongly, they could be those of another server's
     * database, and entries would be saved and deleted there.
     */
    private static void refuseDatabaseThatCantBeReadForSure(byte[] contents, Properties found, String backend) {
        if (contents == null || EventTrailConfigText.isUtf8(contents)) return;
        boolean mysql = backend.equals("mysql");
        for (Text setting : List.of(mysql ? MYSQL_DATABASE : POSTGRESQL_DATABASE, mysql ? MYSQL_HOST : POSTGRESQL_HOST)) {
            if (!hasARawLetter(contents, found, setting.key())) continue;
            throw new EventTrailConfigException(setting.key() + " holds a letter that can't be read for sure, because this file "
                    + "isn't saved as UTF-8. Save it as UTF-8, or write that letter as \\u and four digits. Then check that the "
                    + "names in it are still right. Otherwise this "
                    + "server could use another database. " + CONFIG_FILE_NAME + " was left unchanged.");
        }
    }

    /** What the file would say with a question mark in the place of every letter that isn't written as an escape. */
    private static Properties withoutRawLetters(byte[] contents) throws IOException {
        String text = EventTrailConfigText.read(contents, () -> {});
        int from = text.startsWith("\uFEFF") ? text.lines().findFirst().orElseThrow().length() : 0;
        Properties plain = new Properties();
        plain.load(new StringReader(
                text.substring(0, from) + text.substring(from).replaceAll("[^\\x00-\\x7F]", "?")));
        return plain;
    }

    private static EventTrailConfigException editedMeanwhile() {
        return new EventTrailConfigException(CONFIG_FILE_NAME + " was changed while EventTrail was about to write it, "
                + "so EventTrail left it as it is. Save your changes, then start the server again.");
    }

    private static EventTrailConfigException configFailure(String operation, Throwable cause) {
        return new EventTrailConfigException(
                "Could not " + operation + " " + CONFIG_FILE_NAME
                        + "; any existing file was left unchanged.",
                cause);
    }

    public static String normalizeBackend(String value) {
        String v = value == null ? "sqlite" : value.trim().toLowerCase(Locale.ROOT);
        return switch (v) {
            case "sqlite", "mysql", "postgresql" -> v;
            default -> throw new EventTrailConfigException(
                    "database.backend must be sqlite, mysql, or postgresql.");
        };
    }

    public static String normalizeServerIdForBackend(String backend, String value) {
        String normalizedBackend = normalizeBackend(backend);
        if (isExternalBackend(normalizedBackend)) return validateExternalServerId(value);
        return value == null ? "" : value.trim();
    }

    public static String validateExternalServerId(String value) {
        String normalized = value == null ? "" : value.trim();
        if (normalized.isBlank()) {
            throw new EventTrailConfigException(
                    "database.serverId must not be blank for an external database.");
        }
        if (normalized.codePointCount(0, normalized.length()) > MAX_EXTERNAL_SERVER_ID_LENGTH) {
            throw new EventTrailConfigException(
                    "database.serverId must not exceed " + MAX_EXTERNAL_SERVER_ID_LENGTH + " characters.");
        }
        return normalized;
    }

    private static boolean isExternalBackend(String backend) {
        return switch (backend) {
            case "mysql", "postgresql" -> true;
            default -> false;
        };
    }

    private static WholeNumber number(String key, int defaultValue, int smallest, int largest, Care care) {
        return listed(new WholeNumber(key, defaultValue, smallest, largest, care));
    }

    private static Switch onOff(String key, boolean defaultValue) {
        return listed(new Switch(key, defaultValue));
    }

    private static Text text(String key, String defaultValue) {
        return text(key, defaultValue, String::trim);
    }

    private static Text text(String key, String defaultValue, UnaryOperator<String> form) {
        return listed(new Text(key, defaultValue, form));
    }

    /** A password is kept character by character: a space at its end can belong to it. */
    private static Text password(String key) {
        return text(key, "", UnaryOperator.identity());
    }

    private static <S extends ConfigSetting> S listed(S setting) {
        SETTINGS.add(setting);
        return setting;
    }

    /** Digits as shown in a refusal, at most 40 characters of them. */
    static String shownNumber(String digits) {
        return digits.length() <= 40 ? digits : digits.substring(0, 40) + "...";
    }
}
