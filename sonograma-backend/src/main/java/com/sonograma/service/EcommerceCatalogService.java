package com.sonograma.service;

import com.sonograma.dto.EcommerceCatalogPageDTO;
import com.sonograma.dto.EcommerceProductDTO;
import com.sonograma.dto.EcommerceVariantDTO;
import com.sonograma.entity.Disco;
import com.sonograma.entity.DiscoQrCopy;
import com.sonograma.enums.CondicionDisco;
import com.sonograma.enums.EstadoCopiaDisco;
import com.sonograma.enums.TipoDisco;
import com.sonograma.exception.RecursoNoEncontradoException;
import com.sonograma.exception.SolicitudInvalidaException;
import com.sonograma.repository.DiscoQrCopyRepository;
import com.sonograma.repository.DiscoRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class EcommerceCatalogService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_FILTER_LENGTH = 100;

    private final AudioPreviewService audioPreviewService;
    private final DiscoRepository discoRepository;
    private final DiscoQrCopyRepository discoQrCopyRepository;

    @Value("${sonograma.ecommerce.currency:UYU}")
    private String currency;

    public EcommerceCatalogPageDTO listar(
            String rawQuery,
            String rawGenero,
            String rawTipo,
            Integer anio,
            String sello,
            String artista,
            String pais,
            String estilo,
            CondicionDisco condicion,
            int pagina,
            int tamano) {
        validarPaginacion(pagina, tamano);
        String query = normalizarFiltro(rawQuery, "q");
        String genero = normalizarFiltro(rawGenero, "genero");
        TipoDisco tipo = parseTipo(rawTipo);

        Page<Disco> discos = discoRepository.findEcommerceCatalog(
                query,
                query.isEmpty() ? "" : "%" + query + "%",
                genero,
                tipo,
                anio,
                normalizarFiltro(sello, "sello"),
                normalizarFiltro(artista, "artista"),
                normalizarFiltro(pais, "pais"),
                normalizarFiltro(estilo, "estilo"),
                condicion,
                PageRequest.of(pagina, tamano));

        Map<Long, List<DiscoQrCopy>> copiesByProduct = cargarCopiasDisponibles(discos.getContent());
        List<EcommerceProductDTO> productos = discos.getContent().stream()
                .map(disco -> toProduct(
                        disco,
                        copiesByProduct.getOrDefault(disco.getIdDisco(), List.of())))
                .toList();

        return new EcommerceCatalogPageDTO(
                productos,
                discos.getNumber(),
                discos.getSize(),
                discos.getTotalElements(),
                discos.getTotalPages(),
                discos.hasNext());
    }

    public record Pista(String titulo, Integer segundos, String url) {}

    public List<Pista> listarPrevias(Long id) {
        if (!CondicionDisco.NUEVO.name().equals(obtener(id).condicion())) {
            throw new RecursoNoEncontradoException("Producto de e-commerce", id);
        }
        return audioPreviewService.listarPorDisco(id).stream()
                .filter(preview -> "FOUND".equals(preview.status()))
                .filter(preview -> preview.audioUrl() != null && !preview.audioUrl().isBlank())
                .map(preview -> new Pista(preview.trackName(), preview.durationSeconds(), preview.audioUrl()))
                .toList();
    }

    public EcommerceProductDTO obtener(Long id) {
        if (id == null || id <= 0) {
            throw new SolicitudInvalidaException("El id del producto debe ser mayor que cero.");
        }
        Disco disco = discoRepository.findById(id)
                .orElseThrow(() -> new RecursoNoEncontradoException("Producto de e-commerce", id));
        List<DiscoQrCopy> copies = discoQrCopyRepository
                .findByIdDiscoAndEstadoOrderByCopyNumber(id, EstadoCopiaDisco.DISPONIBLE);
        if (copies.isEmpty()) {
            throw new RecursoNoEncontradoException("Producto de e-commerce", id);
        }
        return toProduct(disco, copies);
    }

    private Map<Long, List<DiscoQrCopy>> cargarCopiasDisponibles(List<Disco> discos) {
        if (discos.isEmpty()) return Map.of();
        List<Long> ids = discos.stream().map(Disco::getIdDisco).toList();
        return discoQrCopyRepository
                .findByIdDiscoInAndEstadoOrderByIdDiscoAscCopyNumberAsc(ids, EstadoCopiaDisco.DISPONIBLE)
                .stream()
                .collect(Collectors.groupingBy(
                        DiscoQrCopy::getIdDisco,
                        LinkedHashMap::new,
                        Collectors.toList()));
    }

    private EcommerceProductDTO toProduct(Disco disco, List<DiscoQrCopy> copies) {
        List<EcommerceVariantDTO> variantes = copies.stream()
                .map(copy -> new EcommerceVariantDTO(
                        copy.getId(),
                        precioEfectivo(disco, copy),
                        condicionEfectiva(disco, copy)))
                .toList();
        BigDecimal precioDesde = variantes.stream()
                .map(EcommerceVariantDTO::precio)
                .filter(Objects::nonNull)
                .min(BigDecimal::compareTo)
                .orElse(null);

        return new EcommerceProductDTO(
                disco.getIdDisco(),
                disco.getCodigoInterno(),
                disco.getArtista(),
                disco.getAlbum(),
                disco.getGenero(),
                disco.getEstilo(),
                disco.getSelloDiscografico(),
                disco.getDescripcion(),
                disco.getAnio(),
                disco.getCondicion() == null ? null : disco.getCondicion().name(),
                disco.getCondicion() == CondicionDisco.USADO ? null : disco.getCondicionFisica(),
                disco.getTipoDisco() == null ? null : disco.getTipoDisco().name(),
                disco.getFormato(),
                disco.getPais(),
                disco.getTracklist(),
                disco.getImagenUrl(),
                disco.getPreviewUrl(),
                disco.getDiscogsUrl(),
                precioDesde,
                currency,
                variantes.size(),
                variantes,
                disco.getFechaActualizacion(),
                disco.getFechaIngreso());
    }

    private BigDecimal precioEfectivo(Disco disco, DiscoQrCopy copy) {
        if (disco.getCondicion() == CondicionDisco.USADO) return copy.getPrecioVenta();
        return copy.getPrecioVenta() != null ? copy.getPrecioVenta() : disco.getPrecioVenta();
    }

    private String condicionEfectiva(Disco disco, DiscoQrCopy copy) {
        String value = copy.getCondicionFisica();
        if (disco.getCondicion() == CondicionDisco.USADO) {
            return value == null || value.isBlank() ? null : value;
        }
        return value == null || value.isBlank() ? disco.getCondicionFisica() : value;
    }

    private void validarPaginacion(int pagina, int tamano) {
        if (pagina < 0) {
            throw new SolicitudInvalidaException("pagina no puede ser negativa.");
        }
        if (tamano < 1 || tamano > MAX_PAGE_SIZE) {
            throw new SolicitudInvalidaException("tamano debe estar entre 1 y " + MAX_PAGE_SIZE + ".");
        }
    }

    private String normalizarFiltro(String value, String name) {
        if (value == null) return "";
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (normalized.length() > MAX_FILTER_LENGTH) {
            throw new SolicitudInvalidaException(name + " no puede superar " + MAX_FILTER_LENGTH + " caracteres.");
        }
        return normalized;
    }

    private TipoDisco parseTipo(String rawTipo) {
        String tipo = normalizarFiltro(rawTipo, "tipo");
        if (tipo.isEmpty()) return null;
        try {
            return TipoDisco.valueOf(tipo.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new SolicitudInvalidaException(
                    "tipo no válido. Valores permitidos: VINILO, CD, DIGITAL, CASSETTE, OTRO.");
        }
    }
}
