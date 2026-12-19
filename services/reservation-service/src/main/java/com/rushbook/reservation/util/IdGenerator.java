package com.rushbook.reservation.util;

import java.util.UUID;

import com.fasterxml.uuid.Generators;
import com.fasterxml.uuid.impl.TimeBasedEpochGenerator;

import org.springframework.stereotype.Component;

/**
 * UUIDv7 ids (DD-20): the first 48 bits are a Unix-millisecond timestamp, so new ids sort after old
 * ones and append to the end of InnoDB's clustered index instead of splitting random pages.
 */
@Component
public class IdGenerator {

    // Thread-safe; increments the random part within the same millisecond, so ids stay ordered.
    private final TimeBasedEpochGenerator generator = Generators.timeBasedEpochGenerator();

    public UUID newId() {
        return generator.generate();
    }
}
