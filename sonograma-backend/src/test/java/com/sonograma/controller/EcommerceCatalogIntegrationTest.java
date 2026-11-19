package com.sonograma.controller;

import com.sonograma.entity.Disco;
import com.sonograma.entity.DiscoQrCopy;
import com.sonograma.enums.CondicionDisco;
import com.sonograma.enums.EstadoCopiaDisco;
import com.sonograma.enums.EstadoDisco;
import com.sonograma.enums.PricingMode;
import com.sonograma.enums.TipoDisco;
import com.sonograma.repository.DiscoQrCopyRepository;
import com.sonograma.repository.DiscoRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class EcommerceCatalogIntegrationTest {

    private static final String API_KEY = "test-ecommerce-key";

    @Autowired private MockMvc mockMvc;
    @Autowired private DiscoRepository discoRepository;
    @Autowired private DiscoQrCopyRepository copyRepository;

    private Disco product;
    private DiscoQrCopy cheaperCopy;
    private String uniqueArtist;

    @BeforeEach
    void setUp() {
        String suffix = String.valueOf(System.nanoTime());
        uniqueArtist = "Ecommerce Artist " + suffix;
        product = discoRepository.saveAndFlush(Disco.builder()
                .codigoInterno("ECOM-" + suffix)
                .codigoQr("aggregate-ecom-" + suffix)
                .artista(uniqueArtist)
                .album("Public Album")
                .genero("Jazz, Funk")
                .estilo("Modal")
                .pais("US")
                .selloDiscografico("Public Label")
                .descripcion("Public description")
                .anio(1960)
                .condicion(CondicionDisco.USADO)
                .condicionFisica("VG+")
                .tipoDisco(TipoDisco.VINILO)
                .formato("LP")
                .precioVenta(new BigDecimal("1500"))
                .estado(EstadoDisco.DISPONIBLE)
                .cantidadCopias(2)
                .pricingMode(PricingMode.MANUAL)
                .build());

        cheaperCopy = saveCopy(1, "ecom-copy-1-" + suffix,
                EstadoCopiaDisco.DISPONIBLE, "1200", "VG");
        saveCopy(2, "ecom-copy-2-" + suffix,
                EstadoCopiaDisco.DISPONIBLE, null, null);
        saveCopy(3, "ecom-copy-sold-" + suffix,
                EstadoCopiaDisco.VENDIDO, "900", "NM");
    }

    @Test
    void rejectsMissingOrInvalidApiKey() throws Exception {
        mockMvc.perform(get("/ecommerce/v1/catalogo"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("API key ausente o inválida."));

        mockMvc.perform(get("/ecommerce/v1/catalogo").header("X-API-Key", "wrong"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void listsOnlyAvailablePhysicalCopiesAndDoesNotLeakOperationalData() throws Exception {
        mockMvc.perform(get("/ecommerce/v1/catalogo")
                        .header("X-API-Key", API_KEY)
                        .param("q", uniqueArtist)
                        .param("condicion", "USADO")
                        .param("genero", "JAZZ")
                        .param("tipo", "vinilo")
                        .param("anio", "1960")
                        .param("sello", "public label")
                        .param("artista", uniqueArtist)
                        .param("pais", "us")
                        .param("estilo", "modal"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.productos", hasSize(1)))
                .andExpect(jsonPath("$.productos[0].id").value(product.getIdDisco()))
                .andExpect(jsonPath("$.productos[0].sku").value(product.getCodigoInterno()))
                .andExpect(jsonPath("$.productos[0].precio").value(1200))
                .andExpect(jsonPath("$.productos[0].moneda").value("UYU"))
                .andExpect(jsonPath("$.productos[0].stockDisponible").value(2))
                .andExpect(jsonPath("$.productos[0].variantes", hasSize(2)))
                .andExpect(jsonPath("$.productos[0].variantes[0].idCopia").value(cheaperCopy.getId()))
                .andExpect(jsonPath("$.productos[0].variantes[0].precio").value(1200))
                .andExpect(jsonPath("$.productos[0].condicion").value("USADO"))
                .andExpect(jsonPath("$.productos[0].condicionFisica").isEmpty())
                .andExpect(jsonPath("$.productos[0].variantes[1].precio").isEmpty())
                .andExpect(jsonPath("$.productos[0].variantes[1].condicionFisica").isEmpty())
                .andExpect(jsonPath("$.productos[0].costo").doesNotExist())
                .andExpect(jsonPath("$.productos[0].numeroFacturaCompra").doesNotExist())
                .andExpect(jsonPath("$.productos[0].variantes[0].codigoQr").doesNotExist())
                .andExpect(jsonPath("$.totalProductos").value(1))
                .andExpect(jsonPath("$.haySiguiente").value(false));
    }

    @Test
    void filtersByNewConditionAndUsesItInPageTotals() throws Exception {
        mockMvc.perform(get("/ecommerce/v1/catalogo")
                        .header("X-API-Key", API_KEY)
                        .param("q", uniqueArtist)
                        .param("condicion", "NUEVO"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalProductos").value(0));

        product.setCondicion(CondicionDisco.NUEVO);
        discoRepository.saveAndFlush(product);
        mockMvc.perform(get("/ecommerce/v1/catalogo")
                        .header("X-API-Key", API_KEY)
                        .param("q", uniqueArtist)
                        .param("condicion", "NUEVO")
                        .param("genero", "jazz")
                        .param("tamano", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.productos[0].condicion").value("NUEVO"))
                .andExpect(jsonPath("$.productos[0].ingresadoEn").isNotEmpty())
                .andExpect(jsonPath("$.totalProductos").value(1));
    }

    @Test
    void returnsDetailAndHidesProductWhenItsLastCopyIsSold() throws Exception {
        mockMvc.perform(get("/ecommerce/v1/catalogo/{id}", product.getIdDisco())
                        .header("X-API-Key", API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stockDisponible").value(2));

        copyRepository.findByIdDiscoAndEstadoOrderByCopyNumber(
                        product.getIdDisco(), EstadoCopiaDisco.DISPONIBLE)
                .forEach(copy -> copy.setEstado(EstadoCopiaDisco.VENDIDO));
        copyRepository.flush();

        mockMvc.perform(get("/ecommerce/v1/catalogo/{id}", product.getIdDisco())
                        .header("X-API-Key", API_KEY))
                .andExpect(status().isNotFound());
    }

    @Test
    void validatesFiltersAndPagination() throws Exception {
        mockMvc.perform(get("/ecommerce/v1/catalogo")
                        .header("X-API-Key", API_KEY)
                        .param("tamano", "101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("tamano debe estar entre 1 y 100."));

        mockMvc.perform(get("/ecommerce/v1/catalogo")
                        .header("X-API-Key", API_KEY)
                        .param("tipo", "libro"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        "tipo no válido. Valores permitidos: VINILO, CD, DIGITAL, CASSETTE, OTRO."));
    }

    @Test
    void usedDetailKeepsIndependentValuesAndExcludesRemovedCopies() throws Exception {
        saveCopy(4, "removed-" + System.nanoTime(), EstadoCopiaDisco.REMOVED, "100", "M");
        saveCopy(5, "available-" + System.nanoTime(), EstadoCopiaDisco.DISPONIBLE, "1900", "NM");
        mockMvc.perform(get("/ecommerce/v1/catalogo/{id}", product.getIdDisco())
                        .header("X-API-Key", API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stockDisponible").value(3))
                .andExpect(jsonPath("$.precio").value(1200))
                .andExpect(jsonPath("$.variantes[0].condicionFisica").value("VG"))
                .andExpect(jsonPath("$.variantes[2].precio").value(1900))
                .andExpect(jsonPath("$.variantes[2].condicionFisica").value("NM"));
    }

    @Test
    void usedWithoutCopyPricesDoesNotPublishParentPrice() throws Exception {
        cheaperCopy.setPrecioVenta(null);
        copyRepository.saveAndFlush(cheaperCopy);
        mockMvc.perform(get("/ecommerce/v1/catalogo/{id}", product.getIdDisco())
                        .header("X-API-Key", API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.precio").isEmpty())
                .andExpect(jsonPath("$.stockDisponible").value(2));
    }

    @Test
    void newProductRetainsGeneralPriceAndConditionFallback() throws Exception {
        product.setCondicion(CondicionDisco.NUEVO);
        discoRepository.saveAndFlush(product);
        mockMvc.perform(get("/ecommerce/v1/catalogo/{id}", product.getIdDisco())
                        .header("X-API-Key", API_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.condicionFisica").value("VG+"))
                .andExpect(jsonPath("$.variantes[1].precio").value(1500))
                .andExpect(jsonPath("$.variantes[1].condicionFisica").value("VG+"));
    }

    private DiscoQrCopy saveCopy(
            int copyNumber,
            String code,
            EstadoCopiaDisco estado,
            String price,
            String condition) {
        return copyRepository.saveAndFlush(DiscoQrCopy.builder()
                .idDisco(product.getIdDisco())
                .copyNumber(copyNumber)
                .codigoQr(code)
                .estado(estado)
                .precioVenta(price == null ? null : new BigDecimal(price))
                .condicionFisica(condition)
                .build());
    }
}
