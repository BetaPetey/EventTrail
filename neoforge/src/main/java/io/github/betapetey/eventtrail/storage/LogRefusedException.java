package io.github.betapetey.eventtrail.storage;

import io.github.betapetey.eventtrail.util.EventTrailFailure;

import java.sql.SQLException;

/** The start found or made no log that can be used. The message is the start's own, without a driver's text or an address. */
final class LogRefusedException extends SQLException implements EventTrailFailure.Carrier {
    private final transient EventTrailFailure failure;

    LogRefusedException(StartResult result, EventTrailFailure failure) {
        super(result.message());
        this.failure = failure;
    }

    @Override
    public EventTrailFailure failure() {
        return failure;
    }
}
