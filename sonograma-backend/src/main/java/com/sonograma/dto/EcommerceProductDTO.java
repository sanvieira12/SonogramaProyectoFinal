package com.sonograma.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/** Contrato público del catálogo. Deliberadamente excluye costos y datos operativos. */
public record EcommerceProductDTO(
        Long id,
        String sku,
        String artista,
        String album,
        String genero,
        String estilo,
        String selloDiscografico,
        String descripcion,
        Integer anio,
        String condicion,
        String condicionFisica,
        String tipo,
        String formato,
        String pais,
        String tracklist,
        String imagenUrl,
        String previewUrl,
        String discogsUrl,
        BigDecimal precio,
        String moneda,
        int stockDisponible,
        List<EcommerceVariantDTO> variantes,
        LocalDateTime actualizadoEn,
        LocalDateTime ingresadoEn
) {
}
