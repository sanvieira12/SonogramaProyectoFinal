package com.sonograma.dto;

import java.util.List;

public record EcommerceCatalogPageDTO(
        List<EcommerceProductDTO> productos,
        int pagina,
        int tamano,
        long totalProductos,
        int totalPaginas,
        boolean haySiguiente
) {
}
