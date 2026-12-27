package io.github.betapetey.eventtrail;

import java.util.Properties;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * One setting of the settings file: its name there, its default, what a written text means, and the value in force.
 *
 * <p>Values are set while the server starts and read afterwards from many threads, so a volatile field is enough.
 */
public abstract sealed class ConfigSetting {
    /** What happens when a number can't be used the way it's written. */
    enum Care {
        /** Outside the limits: the nearest limit. Not a whole number: the default. */
        FORGIVING,
        /**
         * The number of days that decides what gets deleted for good. Outside the limits: the nearest limit. Not a
         * whole number: no start, because a default would delete history by a number nobody wrote.
         */
        DECIDES_DELETION,
        /** A guess could allow more than the admin meant. Anything but digits within the limits: no start. */
        EXACT
    }

    private final String key;

    private ConfigSetting(String key) {
        this.key = key;
    }

    /** The setting's name in the file. */
    public final String key() {
        return key;
    }

    /** The value in force, the way it stands in the file. */
    abstract String text();

    /**
     * Checks a text from the file, null when the setting is missing, and changes nothing yet: the value counts once
     * the returned step runs. That way every setting is checked before the first one changes.
     */
    abstract Runnable prepare(String raw, Consumer<String> warnings);

    /** Sets this one setting without a file; a table that doesn't have it sets the default. */
    public final void setForTest(Properties table) {
        prepare(table.getProperty(key), ignored -> {}).run();
    }

    public static final class WholeNumber extends ConfigSetting {
        private final int defaultValue;
        private final int smallest;
        private final int largest;
        private final Care care;
        private volatile int value;

        WholeNumber(String key, int defaultValue, int smallest, int largest, Care care) {
            super(key);
            this.defaultValue = defaultValue;
            this.smallest = smallest;
            this.largest = largest;
            this.care = care;
            this.value = defaultValue;
        }

        public int get() {
            return value;
        }

        public int defaultValue() {
            return defaultValue;
        }

        /** What this text would mean, without setting anything. */
        public int meaningOf(String raw) {
            if (raw == null) return defaultValue;
            String text = raw.trim();
            if (care == Care.EXACT && !text.matches("[0-9]+")) throw outsideLimits();
            int number;
            try {
                number = Integer.parseInt(text);
            } catch (NumberFormatException unreadable) {
                return switch (care) {
                    case FORGIVING -> defaultValue;
                    case DECIDES_DELETION -> throw unreadableDays(raw);
                    case EXACT -> throw outsideLimits();
                };
            }
            if (care == Care.EXACT) return withinLimits(number);
            return Math.clamp((long) number, smallest, largest);
        }

        /** Sets a number that has been checked before; one outside the limits is refused all the same. */
        void set(int number) {
            value = withinLimits(number);
        }

        @Override
        String text() {
            return Integer.toString(value);
        }

        @Override
        Runnable prepare(String raw, Consumer<String> warnings) {
            int meaning = meaningOf(raw);
            return () -> value = meaning;
        }

        private int withinLimits(int number) {
            if (number < smallest || number > largest) throw outsideLimits();
            return number;
        }

        private EventTrailConfigException outsideLimits() {
            return new EventTrailConfigException(key() + " must be a whole number from " + smallest + " to " + largest
                    + ", written with digits only. EventTrail won't start until it is.");
        }

        private EventTrailConfigException unreadableDays(String raw) {
            String text = raw.trim();
            // Anything but a number stays out of the message: after a backslash, the next line belongs to this one, and a
            // password can stand there.
            String mistake = text.matches("[+-]?[0-9]+")
                    ? " is \"" + EventTrailConfig.shownNumber(text) + "\", a whole number too big to read."
                    : " isn't a whole number. A backslash (\\) at the end of a line can be the reason: it joins the next line"
                            + " to it.";
            return new EventTrailConfigException(key() + mistake
                    + " EventTrail won't start until it's a whole number from " + smallest + " to " + largest
                    + "; 0 keeps all history. " + EventTrailConfig.CONFIG_FILE_NAME
                    + " wasn't changed and nothing was deleted.");
        }
    }

    public static final class Switch extends ConfigSetting {
        private final boolean defaultValue;
        private volatile boolean value;

        Switch(String key, boolean defaultValue) {
            super(key);
            this.defaultValue = defaultValue;
            this.value = defaultValue;
        }

        public boolean get() {
            return value;
        }

        public boolean defaultValue() {
            return defaultValue;
        }

        @Override
        String text() {
            return Boolean.toString(value);
        }

        @Override
        Runnable prepare(String raw, Consumer<String> warnings) {
            boolean meaning = meaningOf(key(), raw, defaultValue, warnings);
            return () -> value = meaning;
        }

        /** What this text would mean, without setting anything. */
        static boolean meaningOf(String key, String raw, boolean defaultValue, Consumer<String> warnings) {
            if (raw == null) return defaultValue;
            String word = raw.trim();
            if (word.equalsIgnoreCase("true")) return true;
            if (word.equalsIgnoreCase("false")) return false;
            // The text itself stays out of the warning: it could be a password in the wrong line.
            warnings.accept(key + " can only be true or false, and something else is written there. EventTrail uses "
                    + "the default, " + defaultValue + ".");
            return defaultValue;
        }
    }

    public static final class Text extends ConfigSetting {
        private final String defaultValue;
        private final UnaryOperator<String> form;
        private volatile String value;

        /** The form turns what's written into what counts: it can take spaces off, or refuse the text. */
        Text(String key, String defaultValue, UnaryOperator<String> form) {
            super(key);
            this.defaultValue = defaultValue;
            this.form = form;
            this.value = defaultValue;
        }

        public String get() {
            return value;
        }

        public String defaultValue() {
            return defaultValue;
        }

        @Override
        String text() {
            return value;
        }

        @Override
        Runnable prepare(String raw, Consumer<String> warnings) {
            String meaning = raw == null ? defaultValue : form.apply(raw);
            return () -> value = meaning;
        }
    }
}
