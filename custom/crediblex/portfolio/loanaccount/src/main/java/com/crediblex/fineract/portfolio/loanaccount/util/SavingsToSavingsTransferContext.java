/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package com.crediblex.fineract.portfolio.loanaccount.util;

import java.util.function.Supplier;

/**
 * Marks the current thread as executing a savings-to-savings account transfer. Both savings legs post their journal
 * entries inside {@code handleWithdrawal} / {@code handleDeposit}, before the transfer record exists, so the savings
 * accounting processors read this flag to recognise the transfer and skip its journal entries.
 */
public final class SavingsToSavingsTransferContext {

    private static final ThreadLocal<Boolean> ACTIVE = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private SavingsToSavingsTransferContext() {}

    public static boolean isActive() {
        return ACTIVE.get();
    }

    public static <T> T run(final Supplier<T> action) {
        final boolean previous = ACTIVE.get();
        ACTIVE.set(Boolean.TRUE);
        try {
            return action.get();
        } finally {
            if (previous) {
                ACTIVE.set(Boolean.TRUE);
            } else {
                ACTIVE.remove();
            }
        }
    }
}
