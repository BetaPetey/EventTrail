package io.github.betapetey.eventtrail.storage;

/** Where a log isn't as EventTrail makes it. {@code incomplete}: something is missing; otherwise something was changed. */
record Difference(boolean incomplete, String words) {
    private static final int LONGEST = 160;

    static Difference missing(String words) {
        return new Difference(true, words);
    }

    static Difference changed(String words) {
        return new Difference(false, words);
    }

    /** Names in a database can hold anything. In the server log they stay on one line and short. */
    static String plain(String text) {
        String clean = text.replaceAll("[^A-Za-z0-9_ .,:()'$-]", "?");
        return clean.length() <= LONGEST ? clean : clean.substring(0, LONGEST) + "...";
    }
}
