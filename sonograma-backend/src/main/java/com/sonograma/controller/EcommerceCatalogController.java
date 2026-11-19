package com.sonograma.controller;

import com.sonograma.dto.EcommerceCatalogPageDTO;
import com.sonograma.dto.EcommerceProductDTO;
import com.sonograma.enums.CondicionDisco;
import com.sonograma.service.EcommerceCatalogService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/ecommerce/v1/catalogo")
@RequiredArgsConstructor
public class EcommerceCatalogController {

    private final EcommerceCatalogService ecommerceCatalogService;

    @GetMapping
    public ResponseEntity<EcommerceCatalogPageDTO> listar(
            @RequestParam(required = false, name = "q") String query,
            @RequestParam(required = false) String genero,
            @RequestParam(required = false) String tipo,
            @RequestParam(required = false) Integer anio,
            @RequestParam(required = false) String sello,
            @RequestParam(required = false) String artista,
            @RequestParam(required = false) String pais,
            @RequestParam(required = false) String estilo,
            @RequestParam(required = false) CondicionDisco condicion,
            @RequestParam(defaultValue = "0") int pagina,
            @RequestParam(defaultValue = "24") int tamano) {
        return ResponseEntity.ok(ecommerceCatalogService.listar(
                query, genero, tipo, anio, sello, artista, pais, estilo, condicion, pagina, tamano));
    }

    @GetMapping("/{id}/previas")
    public java.util.List<EcommerceCatalogService.Pista> listarPrevias(@PathVariable Long id) {
        return ecommerceCatalogService.listarPrevias(id);
    }

    @GetMapping("/{id}")
    public ResponseEntity<EcommerceProductDTO> obtener(@PathVariable Long id) {
        return ResponseEntity.ok(ecommerceCatalogService.obtener(id));
    }
}
