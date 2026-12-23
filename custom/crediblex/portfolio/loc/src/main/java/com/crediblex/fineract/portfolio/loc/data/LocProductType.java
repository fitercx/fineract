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
package com.crediblex.fineract.portfolio.loc.data;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Arrays;
import java.util.List;
import lombok.Getter;
import org.apache.fineract.infrastructure.core.data.EnumOptionData;

@Getter
@Schema(description = "Enum for line of credit product types")
public enum LocProductType {

    RECEIVABLE(1, "Receivable product type"), PAYABLE(2, "Payable product type"), RECEIVABLE_NON_RECOURSE(3,
            "Receivable non recourse product type"), RECEIVABLE_INVOICE_FINANCING(4, "Receivable invoice financing product type");

    private final Integer value;
    private final String description;

    LocProductType(final Integer value, final String description) {
        this.value = value;
        this.description = description;
    }

    public EnumOptionData getEnumOptionsData() {
        return new EnumOptionData(this.value.longValue(), this.name(), this.description);
    }

    public static LocProductType fromInt(final Integer productType) {
        LocProductType locProductType = null;
        if (productType != null) {
            for (final LocProductType type : LocProductType.values()) {
                if (type.value.equals(productType)) {
                    locProductType = type;
                    break;
                }
            }
        }
        return locProductType;
    }

    /**
     * Receivable financing with short disbursal (interest deducted upfront). Does not include non-recourse or invoice
     * financing.
     */
    public boolean isReceivable() {
        return this == RECEIVABLE;
    }

    public boolean isPayable() {
        return this == PAYABLE;
    }

    public boolean isReceivableNonRecourse() {
        return this == RECEIVABLE_NON_RECOURSE;
    }

    public boolean isReceivableInvoiceFinancing() {
        return this == RECEIVABLE_INVOICE_FINANCING;
    }

    /**
     * Invoice / buyer / advance semantics shared by every receivable LOC type.
     */
    public boolean isReceivableFamily() {
        return isReceivable() || isReceivableNonRecourse() || isReceivableInvoiceFinancing();
    }

    public boolean isShortDisbursed() {
        return isReceivable();
    }

    /**
     * Receivable LOC that disburses the full funded amount; interest is repaid at maturity on top of principal.
     */
    public boolean isFullDisbursalReceivable() {
        return isReceivableFamily() && !isShortDisbursed();
    }

    /**
     * Journal entries of loans on these LOC types are not posted to Odoo (yet).
     */
    public boolean isExcludedFromOdoo() {
        return isReceivableNonRecourse() || isReceivableInvoiceFinancing();
    }

    public static List<LocProductType> receivableFamilyTypes() {
        return Arrays.stream(values()).filter(LocProductType::isReceivableFamily).toList();
    }

    public static List<LocProductType> fullDisbursalReceivableTypes() {
        return Arrays.stream(values()).filter(LocProductType::isFullDisbursalReceivable).toList();
    }

    public static List<LocProductType> odooExcludedTypes() {
        return Arrays.stream(values()).filter(LocProductType::isExcludedFromOdoo).toList();
    }
}
