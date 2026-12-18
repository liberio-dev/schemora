package dev.liberio.schemora.internal.resolve;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

/**
 * Checksum of a migration file, computed <b>exactly like Flyway</b>: CRC32 over each line's UTF-8 bytes, without
 * line terminators, ignoring a leading byte-order mark. Being identical to Flyway lets us import an existing
 * {@code flyway_schema_history} and recognise which rows belong to which service. It also means changing only line
 * endings (CRLF vs LF) does not change the checksum.
 */
public final class ChecksumCalculator {

    private ChecksumCalculator() {
    }

    public static int calculate(String content) {
        CRC32 crc32 = new CRC32();
        try (BufferedReader reader = new BufferedReader(new StringReader(content))) {
            String line;
            boolean first = true;
            while ((line = reader.readLine()) != null) {
                if (first) {
                    first = false;
                    if (!line.isEmpty() && line.charAt(0) == '﻿') {
                        line = line.substring(1);
                    }
                }
                crc32.update(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e); // cannot happen for a StringReader
        }
        return (int) crc32.getValue();
    }
}
