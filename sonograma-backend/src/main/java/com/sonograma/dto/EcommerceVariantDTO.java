package com.sonograma.dto;

import java.math.BigDecimal;

/** Variante comprable correspondiente a una copia física disponible. */
public record EcommerceVariantDTO(
        Long idCopia,
        BigDecimal precio,
        String condicionFisica
) {
}
