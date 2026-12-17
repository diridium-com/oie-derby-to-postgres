// SPDX-License-Identifier: MPL-2.0
// Copyright (c) 2026 Diridium Technologies Inc.

package com.diridium.derbytopostgres;

/**
 * A Derby sequence (CREATE SEQUENCE) as its catalog describes it.
 *
 * @param typeName SMALLINT, INTEGER or BIGINT
 * @param next the value Derby hands out next (SYSCS_UTIL.SYSCS_PEEK_AT_SEQUENCE)
 */
record DerbySequence(String name, String typeName, long start, long increment, long minimum, long maximum, boolean cycle,
        long next) {

    DerbySequence withNext(long value) {
        return new DerbySequence(name, typeName, start, increment, minimum, maximum, cycle, value);
    }
}
