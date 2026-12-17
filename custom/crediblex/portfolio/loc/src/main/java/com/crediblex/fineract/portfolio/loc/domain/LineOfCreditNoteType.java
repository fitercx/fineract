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

package com.crediblex.fineract.portfolio.loc.domain;

public enum LineOfCreditNoteType {

    UPDATE("UPDATE"), APPROVE("APPROVE"), ACTIVATE("ACTIVATE"), CLOSE("CLOSE"), DEACTIVATE("DEACTIVATE"), INCREASE_CREDIT_LIMIT(
            "INCREASE_CREDIT_LIMIT"), REDUCE_CREDIT_LIMIT("REDUCE_CREDIT_LIMIT"), UNDO_CLOSE("UNDO_CLOSE"), RE_ACTIVATE(
                    "REACTIVATE"), LOC_APPROVED_BUYERS_UPDATED("LOC_APPROVED_BUYERS_UPDATED"), BLOCK_AMOUNT(
                            "BLOCK_AMOUNT"), UNBLOCK_AMOUNT("UNBLOCK_AMOUNT"), EXPIRY_DATE_CHANGE(
                                    "EXPIRY_DATE_CHANGE"), EXPIRY_DATE_REJECTED("EXPIRY_DATE_REJECTED"), FACILITY_STATUS_CHANGE(
                                            "FACILITY_STATUS_CHANGE"), FACILITY_STATUS_REJECTED("FACILITY_STATUS_REJECTED");

    private final String code;

    LineOfCreditNoteType(String code) {
        this.code = code;
    }

    public String getCode() {
        return this.code;
    }

    @Override
    public String toString() {
        return this.code;
    }
}
