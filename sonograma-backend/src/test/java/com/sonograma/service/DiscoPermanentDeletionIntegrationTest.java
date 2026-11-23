package com.sonograma.service;

import com.sonograma.config.DataInitializer;
import com.sonograma.entity.CatalogAudioPreview;
import com.sonograma.entity.Cliente;
import com.sonograma.entity.DetalleVenta;
import com.sonograma.entity.Disco;
import com.sonograma.entity.DiscoQrCopy;
import com.sonograma.entity.DiscogsManualBatch;
import com.sonograma.entity.PreVenta;
import com.sonograma.entity.PreVentaTransaccion;
import com.sonograma.entity.Reserva;
import com.sonograma.entity.Venta;
import com.sonograma.dto.DiscoResponseDTO;
import com.sonograma.dto.DiscoRequestDTO;
import com.sonograma.dto.DiscoQrCopyCommercialUpdateDTO;
import com.sonograma.dto.DiscoQrCopyCreateDTO;
import com.sonograma.enums.AudioPreviewStatus;
import com.sonograma.enums.CanalVenta;
import com.sonograma.enums.CondicionDisco;
import com.sonograma.enums.EstadoCopiaDisco;
import com.sonograma.enums.EstadoDisco;
import com.sonograma.enums.EstadoPago;
import com.sonograma.enums.EstadoReserva;
import com.sonograma.enums.EstadoVenta;
import com.sonograma.enums.DiscogsManualBatchStatus;
import com.sonograma.enums.DisposicionCopiaReason;
import com.sonograma.enums.PricingMode;
import com.sonograma.enums.TipoEntrega;
import com.sonograma.enums.TipoDisco;
import com.sonograma.exception.ConflictoNegocioException;
import com.sonograma.exception.RecursoNoEncontradoException;
import com.sonograma.repository.ClienteRepository;
import com.sonograma.repository.DetalleVentaRepository;
import com.sonograma.repository.DiscoRepository;
import com.sonograma.repository.DiscoQrCopyRepository;
import com.sonograma.repository.VentaRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("dev")
@Transactional
class DiscoPermanentDeletionIntegrationTest {

    @Autowired private DiscoService discoService;
    @Autowired private VinylFutureCatalogStockService vinylStock;
    @Autowired private DiscoQrCopyService discoQrCopyService;
    @Autowired private QRService qrService;
    @Autowired private DiscoRepository discoRepository;
    @Autowired private DiscoQrCopyRepository discoQrCopyRepository;
    @Autowired private ClienteRepository clienteRepository;
    @Autowired private VentaRepository ventaRepository;
    @Autowired private DetalleVentaRepository detalleVentaRepository;
    @Autowired private DataInitializer dataInitializer;
    @Autowired private EntityManager entityManager;
    @Autowired private MockMvc mockMvc;

    @BeforeEach
    void cleanCatalogTables() {
        entityManager.createNativeQuery("DELETE FROM discogs_import_row").executeUpdate();
        entityManager.createNativeQuery("DELETE FROM discogs_import_job").executeUpdate();
        entityManager.createNativeQuery("DELETE FROM shipping_order_item").executeUpdate();
        entityManager.createNativeQuery("DELETE FROM shipping_order").executeUpdate();
        entityManager.createNativeQuery("DELETE FROM pedido_item").executeUpdate();
        entityManager.createNativeQuery("DELETE FROM pedido").executeUpdate();
        entityManager.createNativeQuery("DELETE FROM reserva").executeUpdate();
        entityManager.createNativeQuery("DELETE FROM pre_venta").executeUpdate();
        entityManager.createNativeQuery("DELETE FROM pre_venta_transaccion").executeUpdate();
        entityManager.createNativeQuery("DELETE FROM catalog_audio_preview").executeUpdate();
        entityManager.createNativeQuery("DELETE FROM disco_qr_copy").executeUpdate();
        entityManager.createNativeQuery("DELETE FROM movimiento_stock").executeUpdate();
        entityManager.createNativeQuery("DELETE FROM detalle_venta").executeUpdate();
        entityManager.createNativeQuery("DELETE FROM deuda").executeUpdate();
        entityManager.createNativeQuery("DELETE FROM venta").executeUpdate();
        entityManager.createNativeQuery("DELETE FROM disco").executeUpdate();
        entityManager.createNativeQuery("DELETE FROM cliente").executeUpdate();
    }

    @Test
    void permanentlyDeletesUnreferencedDiscoAndItsNonHistoricalChildren() {
        Disco disco = saveDisco("DELETE-1");
        entityManager.persist(CatalogAudioPreview.builder()
                .idDisco(disco.getIdDisco())
                .audioUrl("https://audio.test/preview.mp3")
                .source("test")
                .status(AudioPreviewStatus.FOUND)
                .build());
        entityManager.persist(DiscoQrCopy.builder()
                .idDisco(disco.getIdDisco())
                .copyNumber(1)
                .codigoQr("copy-delete-1")
                .estado(EstadoCopiaDisco.DISPONIBLE)
                .build());
        entityManager.flush();

        discoService.eliminarDisco(disco.getIdDisco(), "admin");
        entityManager.clear();

        assertThat(discoRepository.findById(disco.getIdDisco())).isEmpty();
        assertThat(physicalDiscoCount(disco.getIdDisco())).isZero();
        assertThat(count("SELECT COUNT(*) FROM catalog_audio_preview WHERE id_disco = " + disco.getIdDisco())).isZero();
        assertThat(count("SELECT COUNT(*) FROM disco_qr_copy WHERE id_disco = " + disco.getIdDisco())).isZero();
    }

    @Test
    void repeatedReadMappingNeverCreatesCopyWhenAggregateSaysStockExists() {
        Disco disco = saveDisco("READ-SYNC");
        String legacyQr = disco.getCodigoQr();
        assertThat(discoQrCopyRepository.findByIdDiscoOrderByCopyNumber(disco.getIdDisco())).isEmpty();

        discoService.obtenerPorId(disco.getIdDisco());
        discoService.obtenerPorId(disco.getIdDisco());
        entityManager.flush();

        assertThat(discoQrCopyRepository.findByIdDiscoOrderByCopyNumber(disco.getIdDisco()))
                .isEmpty();
        assertThat(discoRepository.findById(disco.getIdDisco())).get()
                .extracting(Disco::getCodigoQr).isEqualTo(legacyQr);
    }

    @Test
    void unreferencedProductDeletionTombstonesAndRetainsManualBatchCopyHistory() {
        DiscogsManualBatch batch = saveManualBatch("PHASE0-DELETE");
        Disco disco = saveDisco("MANUAL-HARD-DELETE");
        DiscoQrCopy copy = discoQrCopyRepository.saveAndFlush(DiscoQrCopy.builder()
                .idDisco(disco.getIdDisco())
                .copyNumber(1)
                .codigoQr("phase0-manual-hard-delete")
                .estado(EstadoCopiaDisco.DISPONIBLE)
                .manualDiscogsBatch(batch)
                .precioVenta(new BigDecimal("1100"))
                .condicionFisica("VG+")
                .build());

        discoService.eliminarDisco(disco.getIdDisco(), "phase0-test");
        entityManager.flush();
        entityManager.clear();

        assertThat(discoRepository.findById(disco.getIdDisco())).isEmpty();
        assertThat(physicalDiscoCount(disco.getIdDisco())).isEqualTo(1);
        assertThat(discoQrCopyRepository.findById(copy.getId())).get().satisfies(retained -> {
            assertThat(retained.getCodigoQr()).isEqualTo("phase0-manual-hard-delete");
            assertThat(retained.getManualDiscogsBatch().getId()).isEqualTo(batch.getId());
            assertThat(retained.getPrecioVenta()).isEqualByComparingTo("1100");
            assertThat(retained.getCondicionFisica()).isEqualTo("VG+");
        });
        assertThat(count("SELECT COUNT(*) FROM discogs_manual_batch WHERE id_discogs_manual_batch = " + batch.getId()))
                .isEqualTo(1);
    }

    @Test
    void historicalSaleReferenceSoftDeletesProductAndRetainsManualBatchCopy() {
        DiscogsManualBatch batch = saveManualBatch("PHASE0-SOFT");
        Disco disco = saveDisco("MANUAL-SOFT-DELETE");
        DiscoQrCopy copy = discoQrCopyRepository.saveAndFlush(DiscoQrCopy.builder()
                .idDisco(disco.getIdDisco())
                .copyNumber(1)
                .codigoQr("phase0-manual-soft-delete")
                .estado(EstadoCopiaDisco.VENDIDO)
                .manualDiscogsBatch(batch)
                .precioVenta(new BigDecimal("1200"))
                .condicionFisica("NM")
                .build());
        saveSale(disco);

        discoService.eliminarDisco(disco.getIdDisco(), "phase0-test");
        entityManager.flush();
        entityManager.clear();

        assertThat(discoRepository.findById(disco.getIdDisco())).isEmpty();
        assertThat(physicalDiscoCount(disco.getIdDisco())).isEqualTo(1);
        assertThat(discoQrCopyRepository.findById(copy.getId())).get().satisfies(retained -> {
            assertThat(retained.getCodigoQr()).isEqualTo("phase0-manual-soft-delete");
            assertThat(retained.getManualDiscogsBatch().getId()).isEqualTo(batch.getId());
        });
    }

    @Test
    void deletingMissingOrAlreadyDeletedDiscoReturnsNotFound() {
        assertThatThrownBy(() -> discoService.eliminarDisco(404L, "admin"))
                .isInstanceOf(RecursoNoEncontradoException.class);

        Disco disco = saveDisco("DELETE-TWICE");
        discoService.eliminarDisco(disco.getIdDisco(), "admin");

        assertThatThrownBy(() -> discoService.eliminarDisco(disco.getIdDisco(), "admin"))
                .isInstanceOf(RecursoNoEncontradoException.class);
    }

    @Test
    void historicalSaleIsPreservedBehindPermanentCatalogTombstone() {
        Disco disco = saveDisco("SOLD-1");
        disco.setVinylFutureSupplierCodeNormalized("SOLD-1");
        discoRepository.saveAndFlush(disco);
        Venta venta = saveSale(disco);

        discoService.eliminarDisco(disco.getIdDisco(), "admin-user");
        entityManager.flush();
        entityManager.clear();

        assertThat(discoRepository.findById(disco.getIdDisco())).isEmpty();
        assertThat(discoRepository.findAll()).noneMatch(item -> item.getIdDisco().equals(disco.getIdDisco()));
        assertThat(physicalDiscoCount(disco.getIdDisco())).isEqualTo(1);
        assertThat(discoRepository.findByIdIncludingCatalogDeleted(disco.getIdDisco()).orElseThrow().getVinylFutureSupplierCodeNormalized()).isNull();
        assertThat(entityManager.createNativeQuery(
                        "SELECT catalog_deleted_by FROM disco WHERE id_disco = " + disco.getIdDisco())
                .getSingleResult()).isEqualTo("admin-user");
        assertThat(ventaRepository.findById(venta.getIdVenta())).isPresent();
        assertThat(detalleVentaRepository.findByVentaIdVenta(venta.getIdVenta())).singleElement()
                .satisfies(detail -> {
                    assertThat(detail.getArtistaSnap()).isEqualTo("Test Artist");
                    assertThat(detail.getCostoAdquisicionUnitarioUyu()).isEqualByComparingTo("500");
                });
    }

    @Test
    void activeReservationBlocksDeletionWithConflictAndKeepsCatalogRecord() {
        Disco disco = saveDisco("RESERVED-1");
        Reserva reserva = new Reserva();
        reserva.setCliente(saveClient());
        reserva.setDisco(disco);
        reserva.setEstado(EstadoReserva.ACTIVA);
        reserva.setFechaReserva(LocalDateTime.now());
        entityManager.persist(reserva);
        entityManager.flush();

        assertThatThrownBy(() -> discoService.eliminarDisco(disco.getIdDisco(), "admin"))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("reserva activa");
        assertThat(discoRepository.findById(disco.getIdDisco())).isPresent();
    }

    @Test
    void pendingPresaleBlocksDeletionWithConflictAndKeepsCatalogRecord() {
        Disco disco = saveDisco("PRESALE-1");
        Cliente cliente = saveClient();
        entityManager.persist(PreVenta.builder()
                .transaccion(savePreVentaTransaction(cliente, "delete-product"))
                .cliente(cliente)
                .disco(disco)
                .fecha(LocalDate.now())
                .cantidad(1)
                .precio(new BigDecimal("1000"))
                .estado("PENDIENTE")
                .artistaSnap(disco.getArtista())
                .albumSnap(disco.getAlbum())
                .build());
        entityManager.flush();

        assertThatThrownBy(() -> discoService.eliminarDisco(disco.getIdDisco(), "admin"))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("preventa pendiente");
        assertThat(discoRepository.findById(disco.getIdDisco())).isPresent();
    }

    @Test
    void tombstoneIsIgnoredByImportDeduplicationAndAllowsAnExplicitNewRecord() {
        Disco old = saveDisco("REIMPORT-1");
        saveSale(old);
        discoService.eliminarDisco(old.getIdDisco(), "admin");
        entityManager.flush();
        entityManager.clear();

        assertThat(discoRepository.findByCodigoInterno("REIMPORT-1")).isEmpty();

        Disco replacement = saveDisco("REIMPORT-1");
        assertThat(replacement.getIdDisco()).isNotEqualTo(old.getIdDisco());
        assertThat(discoRepository.findByCodigoInterno("REIMPORT-1"))
                .get().extracting(Disco::getIdDisco).isEqualTo(replacement.getIdDisco());
    }

    @Test
    void startupInitializationDoesNotRecreatePermanentlyDeletedCatalogRecord() throws Exception {
        Disco disco = saveDisco("STARTUP-1");
        saveSale(disco);
        discoService.eliminarDisco(disco.getIdDisco(), "admin");
        entityManager.flush();
        entityManager.clear();

        dataInitializer.run();
        entityManager.clear();

        assertThat(discoRepository.findById(disco.getIdDisco())).isEmpty();
        assertThat(discoRepository.findByCodigoInterno("STARTUP-1")).isEmpty();
        assertThat(physicalDiscoCount(disco.getIdDisco())).isEqualTo(1);
    }

    @Test
    @WithMockUser(username = "operator", roles = "OPERADOR")
    void nonAdminCannotDeleteCatalogRecord() throws Exception {
        Disco disco = saveDisco("AUTH-1");

        mockMvc.perform(delete("/discos/{id}", disco.getIdDisco()))
                .andExpect(status().isForbidden());

        assertThat(discoRepository.findById(disco.getIdDisco())).isPresent();
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void adminDeleteEndpointReturnsNoContentOnlyAfterPersistenceSucceeds() throws Exception {
        Disco disco = saveDisco("HTTP-1");

        mockMvc.perform(delete("/discos/{id}", disco.getIdDisco()))
                .andExpect(status().isNoContent());
        entityManager.clear();

        assertThat(discoRepository.findById(disco.getIdDisco())).isEmpty();
        assertThat(physicalDiscoCount(disco.getIdDisco())).isZero();
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void deleteEndpointReturnsNotFoundForMissingRecord() throws Exception {
        mockMvc.perform(delete("/discos/{id}", 999999L))
                .andExpect(status().isNotFound());
    }

    @Test
    void deletingOneAvailableCopyKeepsSiblingAndProduct() {
        Disco disco = saveDisco("COPY-2");
        DiscoQrCopy first = saveCopy(disco, 1, EstadoCopiaDisco.DISPONIBLE);
        DiscoQrCopy second = saveCopy(disco, 2, EstadoCopiaDisco.DISPONIBLE);
        disco.setCantidadCopias(2);
        discoRepository.saveAndFlush(disco);

        DiscoResponseDTO result = discoService.eliminarCopia(disco.getIdDisco(), second.getId());
        entityManager.clear();

        assertThat(discoRepository.findById(disco.getIdDisco())).isPresent()
                .get().extracting(Disco::getCantidadCopias).isEqualTo(1);
        assertThat(discoQrCopyRepository.findById(first.getId())).isPresent();
        assertThat(discoQrCopyRepository.findById(second.getId())).isEmpty();
        assertThat(result.getCantidadCopias()).isEqualTo(1);
        assertThat(result.getTotalCopias()).isEqualTo(1);
    }

    @Test
    void deletingAvailableCopyFromMixedInventoryLeavesSoldCopyAndRecalculatesParent() {
        Disco disco = saveDisco("COPY-MIXED");
        DiscoQrCopy available = saveCopy(disco, 1, EstadoCopiaDisco.DISPONIBLE);
        DiscoQrCopy sold = saveCopy(disco, 2, EstadoCopiaDisco.VENDIDO);
        disco.setCantidadCopias(1);
        discoRepository.saveAndFlush(disco);

        discoService.eliminarCopia(disco.getIdDisco(), available.getId());
        entityManager.clear();

        assertThat(discoQrCopyRepository.findById(available.getId())).isEmpty();
        assertThat(discoQrCopyRepository.findById(sold.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.VENDIDO);
        assertThat(discoRepository.findById(disco.getIdDisco())).get().satisfies(remaining -> {
            assertThat(remaining.getCantidadCopias()).isZero();
            assertThat(remaining.getEstado()).isEqualTo(EstadoDisco.VENDIDO);
        });
    }

    @Test
    void deletingOneOfThreeAvailableCopiesLeavesTwo() {
        Disco disco = saveDisco("COPY-3");
        saveCopy(disco, 1, EstadoCopiaDisco.DISPONIBLE);
        saveCopy(disco, 2, EstadoCopiaDisco.DISPONIBLE);
        DiscoQrCopy third = saveCopy(disco, 3, EstadoCopiaDisco.DISPONIBLE);
        disco.setCantidadCopias(3);
        discoRepository.saveAndFlush(disco);

        discoService.eliminarCopia(disco.getIdDisco(), third.getId());

        assertThat(discoQrCopyRepository.findByIdDiscoOrderByCopyNumber(disco.getIdDisco())).hasSize(2);
        assertThat(discoRepository.findById(disco.getIdDisco())).get()
                .extracting(Disco::getCantidadCopias).isEqualTo(2);
    }

    @Test
    void aggregateNewDecrementRetainsPhysicalRowsForThreeToTwoAndOneToZero() {
        Disco threeCopies = saveDisco("NEW-AGGREGATE-3");
        threeCopies.setCondicion(CondicionDisco.NUEVO);
        threeCopies.setCantidadCopias(3);
        discoRepository.saveAndFlush(threeCopies);
        DiscoQrCopy first = saveCopy(threeCopies, 1, EstadoCopiaDisco.DISPONIBLE);
        DiscoQrCopy second = saveCopy(threeCopies, 2, EstadoCopiaDisco.DISPONIBLE);
        DiscoQrCopy third = saveCopy(threeCopies, 3, EstadoCopiaDisco.DISPONIBLE);

        DiscoResponseDTO afterThreeToTwo = discoService.actualizarCopias(threeCopies.getIdDisco(), 2);

        assertThat(afterThreeToTwo.getCantidadCopias()).isEqualTo(2);
        assertThat(afterThreeToTwo.getTotalCopias()).isEqualTo(3);
        assertThat(afterThreeToTwo.getEstado()).isEqualTo("DISPONIBLE");
        assertThat(discoQrCopyRepository.findById(first.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.DISPONIBLE);
        assertThat(discoQrCopyRepository.findById(second.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.DISPONIBLE);
        assertThat(discoQrCopyRepository.findById(third.getId())).get().satisfies(retained -> {
            assertThat(retained.getEstado()).isEqualTo(EstadoCopiaDisco.REMOVED);
            assertThat(retained.getDispositionReason()).isEqualTo(DisposicionCopiaReason.REMOVED_FROM_INVENTORY);
        });
        assertThat(discoRepository.findById(threeCopies.getIdDisco())).get()
                .extracting(Disco::getCodigoQr).isEqualTo(first.getCodigoQr());

        Disco oneCopy = saveDisco("NEW-AGGREGATE-1");
        oneCopy.setCondicion(CondicionDisco.NUEVO);
        discoRepository.saveAndFlush(oneCopy);
        DiscoQrCopy only = saveCopy(oneCopy, 1, EstadoCopiaDisco.DISPONIBLE);

        DiscoResponseDTO afterOneToZero = discoService.actualizarCopias(oneCopy.getIdDisco(), 0);

        assertThat(afterOneToZero.getCantidadCopias()).isZero();
        assertThat(afterOneToZero.getTotalCopias()).isEqualTo(1);
        assertThat(afterOneToZero.getEstado()).isEqualTo("SIN_STOCK");
        assertThat(discoQrCopyRepository.findById(only.getId())).get().satisfies(retained -> {
            assertThat(retained.getEstado()).isEqualTo(EstadoCopiaDisco.REMOVED);
            assertThat(retained.getCodigoQr()).isEqualTo(only.getCodigoQr());
        });
        assertThat(discoRepository.findById(oneCopy.getIdDisco())).get()
                .extracting(Disco::getCodigoQr).isEqualTo(only.getCodigoQr());
    }

    @Test
    void usedAggregateDecrementAndDerivedProductStateBypassesAreRejected() {
        Disco used = saveDisco("USED-AGGREGATE-BLOCK");
        used.setCondicion(CondicionDisco.USADO);
        used.setCantidadCopias(2);
        discoRepository.saveAndFlush(used);
        DiscoQrCopy first = saveCopy(used, 1, EstadoCopiaDisco.DISPONIBLE);
        DiscoQrCopy second = saveCopy(used, 2, EstadoCopiaDisco.DISPONIBLE);

        assertThatThrownBy(() -> discoService.actualizarCopias(used.getIdDisco(), 1))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("copia física exacta");
        assertThatThrownBy(() -> discoService.cambiarEstado(used.getIdDisco(), EstadoDisco.VENDIDO))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("se deriva de sus copias físicas");
        assertThatThrownBy(() -> discoService.cambiarEstado(used.getIdDisco(), EstadoDisco.SIN_STOCK))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("se deriva de sus copias físicas");

        assertThat(discoQrCopyRepository.findById(first.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.DISPONIBLE);
        assertThat(discoQrCopyRepository.findById(second.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.DISPONIBLE);
        assertThat(discoRepository.findById(used.getIdDisco())).get()
                .extracting(Disco::getCantidadCopias).isEqualTo(2);
    }

    @Test
    void copyFromAnotherProductIsRejectedWithoutMutation() {
        Disco firstProduct = saveDisco("COPY-OWNER-A");
        Disco secondProduct = saveDisco("COPY-OWNER-B");
        DiscoQrCopy copy = saveCopy(secondProduct, 1, EstadoCopiaDisco.DISPONIBLE);

        assertThatThrownBy(() -> discoService.eliminarCopia(firstProduct.getIdDisco(), copy.getId()))
                .isInstanceOf(RecursoNoEncontradoException.class);
        assertThat(discoQrCopyRepository.findById(copy.getId())).isPresent();
        assertThat(discoRepository.findById(secondProduct.getIdDisco())).isPresent();
    }

    @Test
    void missingCopyIsRejectedAsNotFound() {
        Disco disco = saveDisco("COPY-MISSING");

        assertThatThrownBy(() -> discoService.eliminarCopia(disco.getIdDisco(), 999999L))
                .isInstanceOf(RecursoNoEncontradoException.class);
        assertThat(discoRepository.findById(disco.getIdDisco())).isPresent();
    }

    @Test
    void soldCopyWithHistoricalSaleCannotBeDeleted() {
        Disco disco = saveDisco("COPY-HISTORY");
        DiscoQrCopy sold = saveCopy(disco, 1, EstadoCopiaDisco.VENDIDO);
        saveSale(disco);

        assertThatThrownBy(() -> discoService.eliminarCopia(disco.getIdDisco(), sold.getId()))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("historial de ventas");
        assertThat(discoQrCopyRepository.findById(sold.getId())).isPresent();
        assertThat(ventaRepository.count()).isEqualTo(1);
    }

    @Test
    void exactSaleSnapshotBlocksOnlyReferencedCopyDeletion() {
        Disco disco = saveDisco("COPY-EXACT-HISTORY");
        DiscoQrCopy referenced = saveCopy(disco, 1, EstadoCopiaDisco.DISPONIBLE);
        DiscoQrCopy sibling = saveCopy(disco, 2, EstadoCopiaDisco.DISPONIBLE);
        disco.setCantidadCopias(2);
        discoRepository.saveAndFlush(disco);
        saveSale(disco, String.valueOf(referenced.getId()));

        assertThatThrownBy(() -> discoService.eliminarCopia(disco.getIdDisco(), referenced.getId()))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("historial de ventas");

        discoService.eliminarCopia(disco.getIdDisco(), sibling.getId());
        assertThat(discoQrCopyRepository.findById(referenced.getId())).isPresent();
        assertThat(discoQrCopyRepository.findById(sibling.getId())).isEmpty();
    }

    @Test
    void exactStatusMutationCannotRestoreHistoricallySoldCopyOutsideCancellation() {
        Disco disco = saveDisco("COPY-STATUS-HISTORY");
        DiscoQrCopy sold = saveCopy(disco, 1, EstadoCopiaDisco.VENDIDO);
        disco.setCantidadCopias(0);
        disco.setEstado(EstadoDisco.VENDIDO);
        discoRepository.saveAndFlush(disco);
        saveSale(disco, String.valueOf(sold.getId()));

        assertThatThrownBy(() -> discoService.cambiarEstadoCopia(
                disco.getIdDisco(), sold.getId(), EstadoCopiaDisco.DISPONIBLE))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("cancelación exacta");

        assertThat(discoQrCopyRepository.findById(sold.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.VENDIDO);
    }

    @Test
    void activeReservationBlocksExactCopyDeletionAndRetainedRemoval() {
        DiscogsManualBatch batch = saveManualBatch("COPY-RESERVATION-GUARD");
        Disco disco = saveDisco("COPY-RESERVATION-GUARD");
        DiscoQrCopy deletable = saveCopy(disco, 1, EstadoCopiaDisco.DISPONIBLE);
        DiscoQrCopy retained = saveManualCopyWithNumber(disco, batch, EstadoCopiaDisco.DISPONIBLE, 2);
        Reserva reserva = new Reserva();
        reserva.setCliente(saveClient());
        reserva.setDisco(disco);
        reserva.setEstado(EstadoReserva.ACTIVA);
        reserva.setFechaReserva(LocalDateTime.now());
        entityManager.persist(reserva);
        entityManager.flush();

        assertThatThrownBy(() -> discoService.eliminarCopia(disco.getIdDisco(), deletable.getId()))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("reserva activa");
        assertThatThrownBy(() -> discoService.retirarCopia(
                disco.getIdDisco(), retained.getId(), DisposicionCopiaReason.OTHER, null, "admin"))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("reserva activa");
        assertThat(discoQrCopyRepository.findById(deletable.getId())).isPresent();
        assertThat(discoQrCopyRepository.findById(retained.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.DISPONIBLE);
    }

    @Test
    void pendingPresaleBlocksExactCopyDeletionAndRetainedRemoval() {
        DiscogsManualBatch batch = saveManualBatch("COPY-PRESALE-GUARD");
        Disco disco = saveDisco("COPY-PRESALE-GUARD");
        DiscoQrCopy deletable = saveCopy(disco, 1, EstadoCopiaDisco.DISPONIBLE);
        DiscoQrCopy retained = saveManualCopyWithNumber(disco, batch, EstadoCopiaDisco.DISPONIBLE, 2);
        Cliente cliente = saveClient();
        entityManager.persist(PreVenta.builder()
                .transaccion(savePreVentaTransaction(cliente, "delete-copy"))
                .cliente(cliente)
                .disco(disco)
                .fecha(LocalDate.now())
                .cantidad(1)
                .precio(new BigDecimal("1000"))
                .estado("PENDIENTE")
                .artistaSnap(disco.getArtista())
                .albumSnap(disco.getAlbum())
                .build());
        entityManager.flush();

        assertThatThrownBy(() -> discoService.eliminarCopia(disco.getIdDisco(), deletable.getId()))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("preventa pendiente");
        assertThatThrownBy(() -> discoService.retirarCopia(
                disco.getIdDisco(), retained.getId(), DisposicionCopiaReason.OTHER, null, "admin"))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("preventa pendiente");
        assertThat(discoQrCopyRepository.findById(deletable.getId())).isPresent();
        assertThat(discoQrCopyRepository.findById(retained.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.DISPONIBLE);
    }

    @Test
    void exactSaleSnapshotBlocksRetainedRemoval() {
        DiscogsManualBatch batch = saveManualBatch("COPY-RETAINED-HISTORY");
        Disco disco = saveDisco("COPY-RETAINED-HISTORY");
        DiscoQrCopy copy = saveManualCopy(disco, batch, EstadoCopiaDisco.DISPONIBLE);
        saveSale(disco, String.valueOf(copy.getId()));

        assertThatThrownBy(() -> discoService.retirarCopia(
                disco.getIdDisco(), copy.getId(), DisposicionCopiaReason.OTHER, null, "admin"))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("historial de ventas");
        assertThat(discoQrCopyRepository.findById(copy.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.DISPONIBLE);
    }

    @Test
    void importedSoldCopyWithoutCommerceCanBeRemovedSafely() {
        Disco disco = saveDisco("COPY-IMPORTED-SOLD");
        DiscoQrCopy sold = saveCopy(disco, 1, EstadoCopiaDisco.VENDIDO);
        disco.setEstado(EstadoDisco.VENDIDO);
        disco.setCantidadCopias(0);
        discoRepository.saveAndFlush(disco);

        discoService.eliminarCopia(disco.getIdDisco(), sold.getId());
        entityManager.clear();

        assertThat(discoQrCopyRepository.findById(sold.getId())).isEmpty();
        assertThat(discoRepository.findById(disco.getIdDisco())).get().satisfies(remaining -> {
            assertThat(remaining.getCantidadCopias()).isZero();
            assertThat(remaining.getEstado()).isEqualTo(EstadoDisco.SIN_STOCK);
        });
    }

    @Test
    void deletingLastAvailableCopyPreservesProductMetadata() {
        Disco disco = saveDisco("COPY-LAST");
        disco.setArtista("Metadata kept");
        disco.setAlbum("Album kept");
        disco.setDiscogsReleaseId(123456L);
        disco.setDiscogsUrl("https://www.discogs.com/release/123456");
        disco.setPrecioVenta(new BigDecimal("850"));
        discoRepository.saveAndFlush(disco);
        DiscoQrCopy only = saveCopy(disco, 1, EstadoCopiaDisco.DISPONIBLE);

        discoService.eliminarCopia(disco.getIdDisco(), only.getId());
        entityManager.clear();

        assertThat(discoRepository.findById(disco.getIdDisco())).get().satisfies(remaining -> {
            assertThat(remaining.getArtista()).isEqualTo("Metadata kept");
            assertThat(remaining.getAlbum()).isEqualTo("Album kept");
            assertThat(remaining.getDiscogsReleaseId()).isEqualTo(123456L);
            assertThat(remaining.getPrecioVenta()).isEqualByComparingTo("850");
            assertThat(remaining.getCantidadCopias()).isZero();
            assertThat(remaining.getEstado()).isEqualTo(EstadoDisco.SIN_STOCK);
        });
    }

    @Test
    void laterManualEditCanAssignNumericSellingPriceToPreviouslyUndefinedPrice() {
        Disco disco = saveDisco("PRICE-EDIT");
        disco.setPrecioVenta(null);
        discoRepository.saveAndFlush(disco);

        DiscoRequestDTO request = new DiscoRequestDTO();
        request.setArtista(disco.getArtista());
        request.setAlbum(disco.getAlbum());
        request.setCondicion(CondicionDisco.USADO);
        request.setTipoDisco(TipoDisco.VINILO);
        request.setPrecioVenta(new BigDecimal("850"));
        request.setPricingMode(PricingMode.MANUAL);

        discoService.actualizarDisco(disco.getIdDisco(), request);
        entityManager.clear();

        assertThat(discoRepository.findById(disco.getIdDisco())).get().satisfies(updated -> {
            assertThat(updated.getPrecioVenta()).isEqualByComparingTo("850");
            assertThat(updated.getPricingMode()).isEqualTo(PricingMode.MANUAL);
        });
    }

    @Test
    void editingSingleAvailableUsedCopyUpdatesItsDisplayedPriceAndCondition() {
        Disco disco = saveDisco("ELECNO-POSSE-EDIT");
        disco.setArtista("Elecno Posse");
        disco.setAlbum("ELECNO POSSE");
        disco.setCondicion(CondicionDisco.USADO);
        disco.setPrecioVenta(new BigDecimal("1035"));
        disco.setCondicionFisica("VG+");
        disco.setPricingMode(PricingMode.MANUAL);
        discoRepository.saveAndFlush(disco);
        DiscoQrCopy copy = saveCopy(disco, 1, EstadoCopiaDisco.DISPONIBLE);
        copy.setPrecioVenta(new BigDecimal("1035"));
        copy.setCondicionFisica("VG+");
        discoQrCopyRepository.saveAndFlush(copy);

        DiscoRequestDTO request = editableRequestFor(disco);
        request.setPrecioVenta(new BigDecimal("1200"));
        request.setCondicionFisica("NM");

        DiscoResponseDTO result = discoService.actualizarDisco(disco.getIdDisco(), request);
        entityManager.flush();
        entityManager.clear();

        assertThat(discoRepository.findById(disco.getIdDisco())).get().satisfies(updated -> {
            assertThat(updated.getPrecioVenta()).isEqualByComparingTo("1200");
            assertThat(updated.getCondicionFisica()).isEqualTo("NM");
        });
        assertThat(discoQrCopyRepository.findById(copy.getId())).get().satisfies(updated -> {
            assertThat(updated.getPrecioVenta()).isEqualByComparingTo("1200");
            assertThat(updated.getCondicionFisica()).isEqualTo("NM");
        });
        assertThat(result.getPrecioVenta()).isEqualByComparingTo("1200");
        assertThat(result.getCondicionFisica()).isEqualTo("NM");
        assertThat(discoService.obtenerCopias(disco.getIdDisco())).singleElement().satisfies(updated -> {
            assertThat(updated.precioVenta()).isEqualByComparingTo("1200");
            assertThat(updated.condicionFisica()).isEqualTo("NM");
        });
    }

    @Test
    void productEditDoesNotOverwriteCommercialDataAcrossMultipleAvailableUsedCopies() {
        Disco disco = saveDisco("MULTI-USED-EDIT");
        disco.setCondicion(CondicionDisco.USADO);
        discoRepository.saveAndFlush(disco);
        DiscoQrCopy first = saveCopy(disco, 1, EstadoCopiaDisco.DISPONIBLE);
        first.setPrecioVenta(new BigDecimal("800"));
        first.setCondicionFisica("VG+");
        DiscoQrCopy second = saveCopy(disco, 2, EstadoCopiaDisco.DISPONIBLE);
        second.setPrecioVenta(new BigDecimal("950"));
        second.setCondicionFisica("NM");
        discoQrCopyRepository.saveAllAndFlush(List.of(first, second));

        DiscoRequestDTO request = editableRequestFor(disco);
        request.setCantidadCopias(2);
        request.setPrecioVenta(new BigDecimal("1100"));
        request.setCondicionFisica("M");

        discoService.actualizarDisco(disco.getIdDisco(), request);
        entityManager.flush();
        entityManager.clear();

        assertThat(discoQrCopyRepository.findById(first.getId())).get().satisfies(updated -> {
            assertThat(updated.getPrecioVenta()).isEqualByComparingTo("800");
            assertThat(updated.getCondicionFisica()).isEqualTo("VG+");
        });
        assertThat(discoQrCopyRepository.findById(second.getId())).get().satisfies(updated -> {
            assertThat(updated.getPrecioVenta()).isEqualByComparingTo("950");
            assertThat(updated.getCondicionFisica()).isEqualTo("NM");
        });
    }

    @Test
    void exactCopyCommercialEditUpdatesOnlyTheSelectedPhysicalCopy() {
        Disco disco = saveDisco("EXACT-COMMERCIAL-EDIT");
        disco.setCondicion(CondicionDisco.USADO);
        disco.setCantidadCopias(2);
        disco.setPrecioVenta(new BigDecimal("700"));
        disco.setCondicionFisica("VG");
        discoRepository.saveAndFlush(disco);
        DiscoQrCopy selected = saveCopy(disco, 1, EstadoCopiaDisco.DISPONIBLE);
        selected.setPrecioVenta(new BigDecimal("700"));
        selected.setCondicionFisica("VG");
        DiscoQrCopy sibling = saveCopy(disco, 2, EstadoCopiaDisco.DISPONIBLE);
        sibling.setPrecioVenta(new BigDecimal("900"));
        sibling.setCondicionFisica("NM");
        discoQrCopyRepository.saveAllAndFlush(List.of(selected, sibling));

        DiscoResponseDTO result = discoService.actualizarDatosComercialesCopia(
                disco.getIdDisco(), selected.getId(),
                new DiscoQrCopyCommercialUpdateDTO(new BigDecimal("825"), " vg+ "));
        entityManager.flush();
        entityManager.clear();

        assertThat(discoQrCopyRepository.findById(selected.getId())).get().satisfies(updated -> {
            assertThat(updated.getPrecioVenta()).isEqualByComparingTo("825");
            assertThat(updated.getCondicionFisica()).isEqualTo("VG+");
        });
        assertThat(discoQrCopyRepository.findById(sibling.getId())).get().satisfies(unchanged -> {
            assertThat(unchanged.getPrecioVenta()).isEqualByComparingTo("900");
            assertThat(unchanged.getCondicionFisica()).isEqualTo("NM");
        });
        assertThat(result.getCantidadCopias()).isEqualTo(2);
        assertThat(discoRepository.findById(disco.getIdDisco())).get().satisfies(parent -> {
            assertThat(parent.getPrecioVenta()).isEqualByComparingTo("700");
            assertThat(parent.getCondicionFisica()).isEqualTo("VG");
        });
    }

    @Test
    void exactCommercialEditSynchronizesSingleAvailableUsedCompatibilityFields() {
        Disco disco = saveDisco("SINGLE-COMMERCIAL-EDIT");
        disco.setCondicion(CondicionDisco.USADO);
        discoRepository.saveAndFlush(disco);
        DiscoQrCopy copy = saveCopy(disco, 1, EstadoCopiaDisco.DISPONIBLE);

        discoService.actualizarDatosComercialesCopia(
                disco.getIdDisco(), copy.getId(),
                new DiscoQrCopyCommercialUpdateDTO(new BigDecimal("1300"), "nm"));
        entityManager.flush();
        entityManager.clear();

        assertThat(discoRepository.findById(disco.getIdDisco())).get().satisfies(parent -> {
            assertThat(parent.getPrecioVenta()).isEqualByComparingTo("1300");
            assertThat(parent.getCondicionFisica()).isEqualTo("NM");
            assertThat(parent.getPricingMode()).isEqualTo(PricingMode.MANUAL);
        });
    }

    @Test
    void removedCopyCommercialDataCannotBeRewritten() {
        Disco disco = saveDisco("REMOVED-COMMERCIAL-EDIT");
        disco.setCondicion(CondicionDisco.USADO);
        discoRepository.saveAndFlush(disco);
        DiscoQrCopy removed = saveCopy(disco, 1, EstadoCopiaDisco.REMOVED);

        assertThatThrownBy(() -> discoService.actualizarDatosComercialesCopia(
                disco.getIdDisco(), removed.getId(),
                new DiscoQrCopyCommercialUpdateDTO(new BigDecimal("999"), "NM")))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("datos históricos");
    }

    @Test
    void manualUsedReceiptCreatesOneExactPricedCopyAndRecalculatesProduct() {
        Disco disco = saveDisco("USED-EXACT-RECEIPT");
        disco.setCondicion(CondicionDisco.USADO);
        disco.setCantidadCopias(0);
        disco.setEstado(EstadoDisco.SIN_STOCK);
        discoRepository.saveAndFlush(disco);

        DiscoResponseDTO result = discoService.agregarCopiaUsada(
                disco.getIdDisco(), new DiscoQrCopyCreateDTO(new BigDecimal("1450"), " vg+ "));
        entityManager.flush();
        entityManager.clear();

        assertThat(result.getCantidadCopias()).isEqualTo(1);
        assertThat(result.getEstado()).isEqualTo("DISPONIBLE");
        assertThat(discoQrCopyRepository.findByIdDiscoOrderByCopyNumber(disco.getIdDisco()))
                .singleElement().satisfies(created -> {
                    assertThat(created.getEstado()).isEqualTo(EstadoCopiaDisco.DISPONIBLE);
                    assertThat(created.getCodigoQr()).isNotBlank();
                    assertThat(created.getPrecioVenta()).isEqualByComparingTo("1450");
                    assertThat(created.getCondicionFisica()).isEqualTo("VG+");
                });
        assertThat(discoRepository.findById(disco.getIdDisco())).get().satisfies(parent -> {
            assertThat(parent.getCantidadCopias()).isEqualTo(1);
            assertThat(parent.getPrecioVenta()).isEqualByComparingTo("1450");
            assertThat(parent.getCondicionFisica()).isEqualTo("VG+");
        });
    }

    @Test
    void manualDiscogsProductRequiresItsImportFlowForAdditionalCopies() {
        DiscogsManualBatch batch = saveManualBatch("USED-RECEIPT-LINEAGE");
        Disco disco = saveDisco("USED-RECEIPT-LINEAGE");
        disco.setCondicion(CondicionDisco.USADO);
        discoRepository.saveAndFlush(disco);
        saveManualCopy(disco, batch, EstadoCopiaDisco.DISPONIBLE);

        assertThatThrownBy(() -> discoService.agregarCopiaUsada(
                disco.getIdDisco(), new DiscoQrCopyCreateDTO(new BigDecimal("1500"), "NM")))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("Importar")
                .hasMessageContaining("procedencia");
        assertThat(discoQrCopyRepository.findByIdDiscoOrderByCopyNumber(disco.getIdDisco())).hasSize(1);
    }

    @Test
    @WithMockUser(username = "operator", roles = "OPERADOR")
    void nonAdminCannotReceiveExactUsedCopy() throws Exception {
        Disco disco = saveDisco("USED-RECEIPT-AUTH");
        disco.setCondicion(CondicionDisco.USADO);
        discoRepository.saveAndFlush(disco);

        mockMvc.perform(post("/discos/{idDisco}/copias", disco.getIdDisco())
                        .contentType(APPLICATION_JSON)
                        .content("{\"precioVenta\":1200,\"condicionFisica\":\"VG+\"}"))
                .andExpect(status().isForbidden());
        assertThat(discoQrCopyRepository.findByIdDiscoOrderByCopyNumber(disco.getIdDisco())).isEmpty();
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void exactCommercialEditEndpointValidatesThatAtLeastOneFieldIsPresent() throws Exception {
        Disco disco = saveDisco("EXACT-COMMERCIAL-HTTP");
        disco.setCondicion(CondicionDisco.USADO);
        discoRepository.saveAndFlush(disco);
        DiscoQrCopy copy = saveCopy(disco, 1, EstadoCopiaDisco.DISPONIBLE);

        mockMvc.perform(patch("/discos/{idDisco}/copias/{idCopia}/datos-comerciales",
                        disco.getIdDisco(), copy.getId())
                        .contentType(APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    @WithMockUser(username = "admin", roles = "ADMIN")
    void adminCanDeleteOneCopyThroughCopySpecificEndpoint() throws Exception {
        Disco disco = saveDisco("COPY-HTTP");
        DiscoQrCopy copy = saveCopy(disco, 1, EstadoCopiaDisco.DISPONIBLE);

        mockMvc.perform(delete("/discos/{idDisco}/copias/{idCopia}", disco.getIdDisco(), copy.getId()))
                .andExpect(status().isOk());

        assertThat(discoQrCopyRepository.findById(copy.getId())).isEmpty();
    }

    @Test
    @WithMockUser(username = "operator", roles = "OPERADOR")
    void nonAdminCannotDeleteOneCopyThroughCopySpecificEndpoint() throws Exception {
        Disco disco = saveDisco("COPY-AUTH");
        DiscoQrCopy copy = saveCopy(disco, 1, EstadoCopiaDisco.DISPONIBLE);

        mockMvc.perform(delete("/discos/{idDisco}/copias/{idCopia}", disco.getIdDisco(), copy.getId()))
                .andExpect(status().isForbidden());
        assertThat(discoQrCopyRepository.findById(copy.getId())).isPresent();
    }

    @Test
    void exactRetainedRemovalPreservesManualIdentityAndProvenance() {
        DiscogsManualBatch batch = saveManualBatch("PHASE1-REMOVE");
        Disco disco = saveDisco("PHASE1-REMOVE");
        DiscoQrCopy copy = saveManualCopy(disco, batch, EstadoCopiaDisco.DISPONIBLE);
        LocalDateTime receivedAt = copy.getCreatedAt();

        DiscoResponseDTO result = discoService.retirarCopia(
                disco.getIdDisco(), copy.getId(), DisposicionCopiaReason.DAMAGED, " sleeve split ", "admin-user");
        entityManager.flush();
        entityManager.clear();

        assertThat(discoQrCopyRepository.findById(copy.getId())).get().satisfies(retained -> {
            assertThat(retained.getId()).isEqualTo(copy.getId());
            assertThat(retained.getCopyNumber()).isEqualTo(copy.getCopyNumber());
            assertThat(retained.getCodigoQr()).isEqualTo(copy.getCodigoQr());
            assertThat(retained.getEstado()).isEqualTo(EstadoCopiaDisco.REMOVED);
            assertThat(retained.getManualDiscogsBatch().getId()).isEqualTo(batch.getId());
            assertThat(retained.getPrecioVenta()).isEqualByComparingTo("1250");
            assertThat(retained.getCondicionFisica()).isEqualTo("VG+");
            assertThat(retained.getCreatedAt()).isEqualTo(receivedAt);
            assertThat(retained.getDispositionReason()).isEqualTo(DisposicionCopiaReason.DAMAGED);
            assertThat(retained.getDispositionNote()).isEqualTo("sleeve split");
            assertThat(retained.getDisposedAt()).isNotNull();
            assertThat(retained.getDisposedBy()).isEqualTo("admin-user");
        });
        assertThat(result.getCantidadCopias()).isZero();
        assertThat(result.getTotalCopias()).isEqualTo(1);
        assertThat(result.getEstado()).isEqualTo("SIN_STOCK");
        assertThat(discoQrCopyRepository.countByIdDiscoAndEstado(
                disco.getIdDisco(), EstadoCopiaDisco.DISPONIBLE)).isZero();
        assertThat(discoQrCopyService.findByCode(copy.getCodigoQr())).extracting(DiscoQrCopy::getId)
                .isEqualTo(copy.getId());
        assertThat(qrService.obtenerPorQRScaneado(copy.getCodigoQr()).getIdDisco()).isEqualTo(disco.getIdDisco());
        Disco persistedProduct = discoRepository.findById(disco.getIdDisco()).orElseThrow();
        assertThatThrownBy(() -> discoQrCopyService.reserveCopies(
                persistedProduct, 1, copy.getId(), copy.getCodigoQr()))
                .isInstanceOf(com.sonograma.exception.ConflictoNegocioException.class)
                .hasMessageContaining("ya no está disponible");
    }

    @Test
    void retainedRemovalRecalculatesTwoToOneAndThreeToTwoFromPhysicalRows() {
        Disco twoCopyProduct = saveDisco("RETAINED-2-TO-1");
        twoCopyProduct.setCantidadCopias(2);
        discoRepository.saveAndFlush(twoCopyProduct);
        DiscoQrCopy first = saveCopy(twoCopyProduct, 1, EstadoCopiaDisco.DISPONIBLE);
        DiscoQrCopy second = saveCopy(twoCopyProduct, 2, EstadoCopiaDisco.DISPONIBLE);
        String secondQr = second.getCodigoQr();

        DiscoResponseDTO afterTwoToOne = discoService.retirarCopia(
                twoCopyProduct.getIdDisco(), second.getId(),
                DisposicionCopiaReason.REMOVED_FROM_INVENTORY, "duplicate receipt", "admin");

        assertThat(afterTwoToOne.getCantidadCopias()).isEqualTo(1);
        assertThat(afterTwoToOne.getTotalCopias()).isEqualTo(2);
        assertThat(afterTwoToOne.getEstado()).isEqualTo("DISPONIBLE");
        assertThat(discoQrCopyRepository.findById(first.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.DISPONIBLE);
        assertThat(discoQrCopyRepository.findById(second.getId())).get().satisfies(retained -> {
            assertThat(retained.getEstado()).isEqualTo(EstadoCopiaDisco.REMOVED);
            assertThat(retained.getCodigoQr()).isEqualTo(secondQr);
        });

        Disco threeCopyProduct = saveDisco("RETAINED-3-TO-2");
        threeCopyProduct.setCantidadCopias(3);
        discoRepository.saveAndFlush(threeCopyProduct);
        saveCopy(threeCopyProduct, 1, EstadoCopiaDisco.DISPONIBLE);
        DiscoQrCopy removedFromThree = saveCopy(threeCopyProduct, 2, EstadoCopiaDisco.DISPONIBLE);
        saveCopy(threeCopyProduct, 3, EstadoCopiaDisco.DISPONIBLE);

        DiscoResponseDTO afterThreeToTwo = discoService.retirarCopia(
                threeCopyProduct.getIdDisco(), removedFromThree.getId(),
                DisposicionCopiaReason.DATA_ENTRY_CORRECTION, null, "admin");

        assertThat(afterThreeToTwo.getCantidadCopias()).isEqualTo(2);
        assertThat(afterThreeToTwo.getTotalCopias()).isEqualTo(3);
        assertThat(afterThreeToTwo.getEstado()).isEqualTo("DISPONIBLE");
        assertThat(discoQrCopyRepository.countByIdDiscoAndEstado(
                threeCopyProduct.getIdDisco(), EstadoCopiaDisco.DISPONIBLE)).isEqualTo(2);
    }

    @Test
    void removingAvailableSiblingKeepsSoldHistoryAndDerivesSoldParentAtZeroAvailable() {
        Disco disco = saveDisco("RETAINED-AVAILABLE-SOLD");
        DiscoQrCopy available = saveCopy(disco, 1, EstadoCopiaDisco.DISPONIBLE);
        DiscoQrCopy sold = saveCopy(disco, 2, EstadoCopiaDisco.VENDIDO);

        DiscoResponseDTO result = discoService.retirarCopia(
                disco.getIdDisco(), available.getId(), DisposicionCopiaReason.OTHER, null, "admin");

        assertThat(result.getCantidadCopias()).isZero();
        assertThat(result.getTotalCopias()).isEqualTo(2);
        assertThat(result.getEstado()).isEqualTo("VENDIDO");
        assertThat(discoQrCopyRepository.findById(available.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.REMOVED);
        assertThat(discoQrCopyRepository.findById(sold.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.VENDIDO);
    }

    @Test
    void soldAlreadyRemovedAndWrongProductRetainedRemovalAreRejected() {
        DiscogsManualBatch batch = saveManualBatch("PHASE1-REJECT");
        Disco disco = saveDisco("PHASE1-REJECT-A");
        Disco other = saveDisco("PHASE1-REJECT-B");
        DiscoQrCopy sold = saveManualCopy(disco, batch, EstadoCopiaDisco.VENDIDO);
        DiscoQrCopy removed = saveManualCopyWithNumber(disco, batch, EstadoCopiaDisco.REMOVED, 2);

        assertThatThrownBy(() -> discoService.retirarCopia(
                disco.getIdDisco(), sold.getId(), DisposicionCopiaReason.OTHER, null, null))
                .isInstanceOf(ConflictoNegocioException.class).hasMessageContaining("vendida");
        assertThatThrownBy(() -> discoService.retirarCopia(
                disco.getIdDisco(), removed.getId(), DisposicionCopiaReason.OTHER, null, null))
                .isInstanceOf(ConflictoNegocioException.class).hasMessageContaining("ya fue retirada");
        assertThatThrownBy(() -> discoService.retirarCopia(
                other.getIdDisco(), sold.getId(), DisposicionCopiaReason.OTHER, null, null))
                .isInstanceOf(RecursoNoEncontradoException.class);
        assertThat(discoQrCopyRepository.findById(sold.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.VENDIDO);
    }

    @Test
    void manualCopyDeleteRemovalAndProductStatusBypassesAreRejected() {
        DiscogsManualBatch batch = saveManualBatch("PHASE1-BYPASS");
        Disco disco = saveDisco("PHASE1-BYPASS");
        DiscoQrCopy copy = saveManualCopy(disco, batch, EstadoCopiaDisco.DISPONIBLE);

        assertThatThrownBy(() -> discoService.actualizarCopias(disco.getIdDisco(), 0))
                .isInstanceOf(ConflictoNegocioException.class).hasMessageContaining("copia física exacta");
        assertThatThrownBy(() -> discoService.actualizarCopias(disco.getIdDisco(), 2))
                .isInstanceOf(ConflictoNegocioException.class).hasMessageContaining("recepción exacta");
        assertThatThrownBy(() -> discoService.eliminarCopia(disco.getIdDisco(), copy.getId()))
                .isInstanceOf(ConflictoNegocioException.class).hasMessageContaining("motivo explícito");
        assertThatThrownBy(() -> discoService.cambiarEstadoCopia(
                disco.getIdDisco(), copy.getId(), EstadoCopiaDisco.REMOVED))
                .isInstanceOf(ConflictoNegocioException.class).hasMessageContaining("motivo explícito");
        assertThatThrownBy(() -> discoService.cambiarEstado(disco.getIdDisco(), EstadoDisco.VENDIDO))
                .isInstanceOf(ConflictoNegocioException.class).hasMessageContaining("copias físicas");
        assertThatThrownBy(() -> discoService.cambiarEstado(disco.getIdDisco(), EstadoDisco.SIN_STOCK))
                .isInstanceOf(ConflictoNegocioException.class).hasMessageContaining("copias físicas");
        assertThat(discoQrCopyRepository.findById(copy.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.DISPONIBLE);
    }

    @Test
    void manualAvailableCopiesCanBeMarkedSoldExactlyWithoutCreatingSales() {
        DiscogsManualBatch batch = saveManualBatch("MANUAL-STATUS-SOLD");
        Disco disco = saveDisco("MANUAL-STATUS-SOLD");
        disco.setCondicion(CondicionDisco.USADO);
        disco.setCantidadCopias(2);
        discoRepository.saveAndFlush(disco);
        DiscoQrCopy selected = saveManualCopyWithNumber(
                disco, batch, EstadoCopiaDisco.DISPONIBLE, 1);
        DiscoQrCopy sibling = saveManualCopyWithNumber(
                disco, batch, EstadoCopiaDisco.DISPONIBLE, 2);

        DiscoResponseDTO afterFirst = discoService.cambiarEstadoCopia(
                disco.getIdDisco(), selected.getId(), EstadoCopiaDisco.VENDIDO);

        assertThat(afterFirst.getCantidadCopias()).isEqualTo(1);
        assertThat(afterFirst.getEstado()).isEqualTo("DISPONIBLE");
        assertThat(discoQrCopyRepository.findById(selected.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.VENDIDO);
        assertThat(discoQrCopyRepository.findById(sibling.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.DISPONIBLE);

        DiscoResponseDTO afterSecond = discoService.cambiarEstadoCopia(
                disco.getIdDisco(), sibling.getId(), EstadoCopiaDisco.VENDIDO);

        assertThat(afterSecond.getCantidadCopias()).isZero();
        assertThat(afterSecond.getEstado()).isEqualTo("VENDIDO");
        assertThat(ventaRepository.count()).isZero();
        assertThat(detalleVentaRepository.count()).isZero();
    }

    @Test
    void exactCopyCannotBeMarkedSoldWhileProductHasPendingCommitments() {
        Disco reservedDisco = saveDisco("STATUS-SOLD-RESERVED");
        DiscoQrCopy reservedCopy = saveCopy(
                reservedDisco, 1, EstadoCopiaDisco.DISPONIBLE);
        Reserva reserva = new Reserva();
        reserva.setCliente(saveClient());
        reserva.setDisco(reservedDisco);
        reserva.setEstado(EstadoReserva.ACTIVA);
        reserva.setFechaReserva(LocalDateTime.now());
        entityManager.persist(reserva);

        Disco presaleDisco = saveDisco("STATUS-SOLD-PRESALE");
        DiscoQrCopy presaleCopy = saveCopy(
                presaleDisco, 1, EstadoCopiaDisco.DISPONIBLE);
        Cliente presaleClient = saveClient();
        entityManager.persist(PreVenta.builder()
                .transaccion(savePreVentaTransaction(presaleClient, "status-sold"))
                .cliente(presaleClient)
                .disco(presaleDisco)
                .fecha(LocalDate.now())
                .cantidad(1)
                .precio(new BigDecimal("1000"))
                .estado("PENDIENTE")
                .artistaSnap(presaleDisco.getArtista())
                .albumSnap(presaleDisco.getAlbum())
                .build());
        entityManager.flush();

        assertThatThrownBy(() -> discoService.cambiarEstadoCopia(
                reservedDisco.getIdDisco(), reservedCopy.getId(), EstadoCopiaDisco.VENDIDO))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("reserva activa");
        assertThatThrownBy(() -> discoService.cambiarEstadoCopia(
                presaleDisco.getIdDisco(), presaleCopy.getId(), EstadoCopiaDisco.VENDIDO))
                .isInstanceOf(ConflictoNegocioException.class)
                .hasMessageContaining("preventa pendiente");

        assertThat(discoQrCopyRepository.findById(reservedCopy.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.DISPONIBLE);
        assertThat(discoQrCopyRepository.findById(presaleCopy.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.DISPONIBLE);
    }

    @Test
    @WithMockUser(username = "retirement-admin", roles = "ADMIN")
    void retainedRemovalEndpointRequiresReasonAndPersistsAuthenticatedActor() throws Exception {
        DiscogsManualBatch batch = saveManualBatch("PHASE1-HTTP");
        Disco disco = saveDisco("PHASE1-HTTP");
        DiscoQrCopy copy = saveManualCopy(disco, batch, EstadoCopiaDisco.DISPONIBLE);

        mockMvc.perform(post("/discos/{idDisco}/copias/{idCopia}/retiro", disco.getIdDisco(), copy.getId())
                        .contentType(APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/discos/{idDisco}/copias/{idCopia}/retiro", disco.getIdDisco(), copy.getId())
                        .contentType(APPLICATION_JSON)
                        .content("{\"reason\":\"REMOVED_FROM_INVENTORY\",\"note\":\"customer request\"}"))
                .andExpect(status().isOk());
        entityManager.flush();
        entityManager.clear();

        assertThat(discoQrCopyRepository.findById(copy.getId())).get().satisfies(retained -> {
            assertThat(retained.getEstado()).isEqualTo(EstadoCopiaDisco.REMOVED);
            assertThat(retained.getDispositionReason()).isEqualTo(DisposicionCopiaReason.REMOVED_FROM_INVENTORY);
            assertThat(retained.getDisposedBy()).isEqualTo("retirement-admin");
        });
    }

    @Test
    @WithMockUser(username = "operator", roles = "OPERADOR")
    void retainedRemovalEndpointRemainsAdminOnly() throws Exception {
        Disco disco = saveDisco("RETAINED-AUTH");
        DiscoQrCopy copy = saveCopy(disco, 1, EstadoCopiaDisco.DISPONIBLE);

        mockMvc.perform(post("/discos/{idDisco}/copias/{idCopia}/retiro", disco.getIdDisco(), copy.getId())
                        .contentType(APPLICATION_JSON)
                        .content("{\"reason\":\"OTHER\"}"))
                .andExpect(status().isForbidden());

        assertThat(discoQrCopyRepository.findById(copy.getId())).get()
                .extracting(DiscoQrCopy::getEstado).isEqualTo(EstadoCopiaDisco.DISPONIBLE);
    }

    @Test
    void archivedSupplierIdentityCanBeReceivedAgainWithoutRevivingSoldHistory() {
        Disco archived = saveDisco("ENF003V");
        archived.setVinylFutureSupplierCodeNormalized("ENF003V");
        archived.setCatalogDeletedAt(LocalDateTime.now());
        archived.setEstado(EstadoDisco.VENDIDO);
        archived = discoRepository.saveAndFlush(archived);
        Long archivedId = archived.getIdDisco();
        var result = vinylStock.addStock("ENF003V", 1,
            () -> Disco.builder().codigoInterno("ENF003V").codigoQr("new-vf-identity")
                .artista("Break 3000").album("Plastique People").pricingMode(PricingMode.AUTO).build(),
            ignored -> { });
        entityManager.flush();
        entityManager.clear();
        assertThat(result.disco().getIdDisco()).isNotEqualTo(archivedId);
        assertThat(result.addedCopies()).isEqualTo(1);
        Disco retained = discoRepository.findByIdIncludingCatalogDeleted(archivedId).orElseThrow();
        assertThat(retained.getCatalogDeletedAt()).isNotNull();
        assertThat(retained.getEstado()).isEqualTo(EstadoDisco.VENDIDO);
        assertThat(retained.getCodigoInterno()).isEqualTo("ENF003V");
        assertThat(retained.getVinylFutureSupplierCodeNormalized()).isNull();
        assertThat(discoRepository.findByVinylFutureSupplierCodeNormalized("ENF003V"))
            .get().extracting(Disco::getIdDisco).isEqualTo(result.disco().getIdDisco());
    }

    private Disco saveDisco(String code) {
        return discoRepository.saveAndFlush(Disco.builder()
                .codigoInterno(code)
                .codigoQr("legacy-" + code + "-" + System.nanoTime())
                .artista("Test Artist")
                .album("Test Album")
                .estado(EstadoDisco.DISPONIBLE)
                .cantidadCopias(1)
                .pricingMode(PricingMode.AUTO)
                .build());
    }

    private DiscoRequestDTO editableRequestFor(Disco disco) {
        DiscoRequestDTO request = new DiscoRequestDTO();
        request.setCodigoInterno(disco.getCodigoInterno());
        request.setArtista(disco.getArtista());
        request.setAlbum(disco.getAlbum());
        request.setCondicion(disco.getCondicion() == null ? CondicionDisco.USADO : disco.getCondicion());
        request.setTipoDisco(disco.getTipoDisco() == null ? TipoDisco.VINILO : disco.getTipoDisco());
        request.setPricingMode(PricingMode.MANUAL);
        return request;
    }

    private Cliente saveClient() {
        Cliente client = new Cliente();
        client.setNombre("Test");
        client.setApellido("Client");
        client.setCedula("CI-" + System.nanoTime());
        client.setActivo(true);
        return clienteRepository.save(client);
    }

    private PreVentaTransaccion savePreVentaTransaction(Cliente cliente, String suffix) {
        PreVentaTransaccion transaction = PreVentaTransaccion.builder()
                .cliente(cliente)
                .fecha(LocalDate.now())
                .idempotencyKey("test-" + suffix + "-" + cliente.getIdCliente())
                .build();
        entityManager.persist(transaction);
        return transaction;
    }

    private DiscogsManualBatch saveManualBatch(String source) {
        DiscogsManualBatch batch = DiscogsManualBatch.builder()
                .customerCode(source)
                .normalizedCustomerCode(source)
                .status(DiscogsManualBatchStatus.OPEN)
                .build();
        entityManager.persist(batch);
        entityManager.flush();
        return batch;
    }

    private DiscoQrCopy saveCopy(Disco disco, int number, EstadoCopiaDisco state) {
        return discoQrCopyRepository.saveAndFlush(DiscoQrCopy.builder()
                .idDisco(disco.getIdDisco())
                .copyNumber(number)
                .codigoQr("copy-" + disco.getIdDisco() + "-" + number + "-" + System.nanoTime())
                .estado(state)
                .build());
    }

    private DiscoQrCopy saveManualCopy(Disco disco, DiscogsManualBatch batch, EstadoCopiaDisco state) {
        return saveManualCopyWithNumber(disco, batch, state, 1);
    }

    private DiscoQrCopy saveManualCopyWithNumber(
            Disco disco, DiscogsManualBatch batch, EstadoCopiaDisco state, int number) {
        return discoQrCopyRepository.saveAndFlush(DiscoQrCopy.builder()
                .idDisco(disco.getIdDisco())
                .copyNumber(number)
                .codigoQr("manual-" + disco.getIdDisco() + "-" + number + "-" + System.nanoTime())
                .estado(state)
                .manualDiscogsBatch(batch)
                .precioVenta(new BigDecimal("1250"))
                .condicionFisica("VG+")
                .build());
    }

    private Venta saveSale(Disco disco) {
        return saveSale(disco, null);
    }

    private Venta saveSale(Disco disco, String copyIdsSnapshot) {
        Venta venta = ventaRepository.save(Venta.builder()
                .cliente(saveClient())
                .disco(disco)
                .fechaVenta(LocalDateTime.now())
                .canalVenta(CanalVenta.LOCAL)
                .tipoEntrega(TipoEntrega.RETIRO)
                .estado(EstadoVenta.COMPLETADA)
                .estadoPago(EstadoPago.PAGADO)
                .totalFinal(new BigDecimal("1000"))
                .build());
        detalleVentaRepository.save(DetalleVenta.builder()
                .venta(venta)
                .disco(disco)
                .precioUnitario(new BigDecimal("1000"))
                .cantidad(1)
                .artistaSnap(disco.getArtista())
                .albumSnap(disco.getAlbum())
                .codigoSnap(disco.getCodigoInterno())
                .costoAdquisicionUnitarioUyu(new BigDecimal("500"))
                .copyIdsSnapshot(copyIdsSnapshot)
                .build());
        entityManager.flush();
        return venta;
    }

    private int physicalDiscoCount(Long id) {
        return count("SELECT COUNT(*) FROM disco WHERE id_disco = " + id);
    }

    private int count(String sql) {
        return ((Number) entityManager.createNativeQuery(sql).getSingleResult()).intValue();
    }
}
