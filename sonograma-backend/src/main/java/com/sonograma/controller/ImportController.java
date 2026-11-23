package com.sonograma.controller;

import com.sonograma.dto.InvoiceItem;
import com.sonograma.dto.InvoiceParseResult;
import com.sonograma.dto.InvoiceProductConsolidationDTO;
import com.sonograma.dto.InvoiceSourceRowDTO;
import com.sonograma.dto.ParsedInvoice;
import com.sonograma.dto.AudioPreviewDTO;
import com.sonograma.dto.TrackInfo;
import com.sonograma.dto.VinylPageData;
import com.sonograma.dto.VinylFutureImportJobDTO;
import com.sonograma.dto.VinylFutureImportJobItemDTO;
import com.sonograma.dto.VinylFutureImportJobStartDTO;
import com.sonograma.dto.VinylFutureImportSummaryDTO;
import com.sonograma.dto.VinylFutureInvoiceValidationDTO;
import com.sonograma.dto.VinylFutureManualConfirmRequestDTO;
import com.sonograma.dto.VinylFutureManualImportResultDTO;
import com.sonograma.dto.VinylFutureManualPreviewDTO;
import com.sonograma.dto.VinylFutureManualSearchRequestDTO;
import com.sonograma.dto.VinylFuturePendingItemDTO;
import com.sonograma.entity.Disco;
import com.sonograma.entity.Pedido;
import com.sonograma.enums.CondicionDisco;
import com.sonograma.enums.EstadoDisco;
import com.sonograma.enums.PricingMode;
import com.sonograma.enums.TipoDisco;
import com.sonograma.enums.VinylFutureImportJobStatus;
import com.sonograma.repository.DiscoRepository;
import com.sonograma.service.CsvExportService;
import com.sonograma.service.AudioPreviewService;
import com.sonograma.service.CatalogPricingService;
import com.sonograma.service.PreVentaCodeMatcher;
import com.sonograma.service.DiscoQrCopyService;
import com.sonograma.service.PdfInvoiceParser;
import com.sonograma.service.ShippingOrderService;
import com.sonograma.service.ImportMetadataNormalizer;
import com.sonograma.service.VinylFutureScraperService;
import com.sonograma.service.VinylFutureSearchService;
import com.sonograma.service.VinylFutureAssetService;
import com.sonograma.service.VinylFutureImportBatchService;
import com.sonograma.service.ZipBundleService;
import com.sonograma.service.PedidoService;
import com.sonograma.service.VinylFutureManualImportService;
import com.sonograma.service.VinylFutureCatalogStockService;
import com.sonograma.service.VinylFutureIdentityNormalizer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;

import jakarta.annotation.PreDestroy;
@RestController
@RequestMapping("/importar")
@RequiredArgsConstructor
@Slf4j
public class ImportController {

    private static final Duration VALIDATION_TTL = Duration.ofMinutes(30);
    private static final int MAX_VALIDATIONS = 20;

    private final PdfInvoiceParser pdfParser;
    private final VinylFutureSearchService vinylFutureSearch;
    private final VinylFutureScraperService vinylFutureScraper;
    private final VinylFutureAssetService vinylFutureAssetService;
    private final CsvExportService csvExport;
    private final ZipBundleService zipBundle;
    private final DiscoRepository discoRepository;
    private final ShippingOrderService shippingOrderService;
    private final AudioPreviewService audioPreviewService;
    private final DiscoQrCopyService qrCopyService;
    private final CatalogPricingService catalogPricingService;
    private final VinylFutureImportBatchService importBatchService;
    private final PedidoService pedidoService;
    private final VinylFutureManualImportService manualImportService;
    private final VinylFutureCatalogStockService catalogStockService;
    private final VinylFutureIdentityNormalizer vinylFutureIdentityNormalizer;
    private final PreVentaCodeMatcher preVentaCodeMatcher;
    private final PlatformTransactionManager transactionManager;
    private final ExecutorService importPool = Executors.newFixedThreadPool(4);
    private final Map<String, VinylFutureJobState> vinylFutureJobs = new ConcurrentHashMap<>();
    private final Map<String, VinylFutureValidationSession> vinylFutureValidations = new ConcurrentHashMap<>();

    @PostMapping("/vinylfuture/validar")
    public ResponseEntity<VinylFutureInvoiceValidationDTO> validarFacturaVinylFuture(
            @RequestParam MultipartFile file) {
        cleanupValidations();
        VinylFutureValidationSession session = createValidationSession(file);
        vinylFutureValidations.put(session.validation().validationId(), session);
        cleanupValidationOverflow();
        return ResponseEntity.ok(session.validation());
    }

    @PostMapping("/vinylfuture/validaciones/{validationId}/confirmar")
    public ResponseEntity<VinylFutureImportJobStartDTO> confirmarFacturaVinylFuture(
            @PathVariable String validationId,
            @RequestParam(defaultValue = "false") boolean continuarParcial) {
        cleanupValidations();
        VinylFutureValidationSession session = vinylFutureValidations.remove(validationId);
        if (session == null) {
            throw new ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "La validación venció o no existe. Volvé a validar la factura."
            );
        }
        if (session.validation().requiresReview() && !continuarParcial) {
            vinylFutureValidations.put(validationId, session);
            throw new ResponseStatusException(
                HttpStatus.CONFLICT,
                "La factura tiene elementos pendientes. Confirmá expresamente la importación parcial."
            );
        }
        return startVinylFutureJob(session, continuarParcial);
    }

    @DeleteMapping("/vinylfuture/validaciones/{validationId}")
    public ResponseEntity<Void> cancelarValidacionVinylFuture(@PathVariable String validationId) {
        vinylFutureValidations.remove(validationId);
        return ResponseEntity.noContent().build();
    }

    /**
     * Primary PDF flow: imports complete records into the catalog without forcing a download.
     */
    @PostMapping("/vinylfuture-catalogo")
    public ResponseEntity<VinylFutureImportJobStartDTO> importarFacturaAlCatalogo(
            @RequestParam MultipartFile file) {
        VinylFutureValidationSession session = createValidationSession(file);
        if (session.validation().requiresReview()) {
            throw new ResponseStatusException(
                HttpStatus.CONFLICT,
                "Se detectaron problemas en la factura. Usá la validación previa para revisar y confirmar los elementos válidos."
            );
        }
        return startVinylFutureJob(session, false);
    }

    private ResponseEntity<VinylFutureImportJobStartDTO> startVinylFutureJob(
            VinylFutureValidationSession session,
            boolean partialImport) {
        String jobId = UUID.randomUUID().toString();
        VinylFutureJobState job = new VinylFutureJobState(jobId);
        job.currentStep = "Factura recibida";
        job.setValidation(session.validation());
        vinylFutureJobs.put(jobId, job);
        importPool.submit(() -> runVinylFutureJob(job, session, partialImport));
        return ResponseEntity.accepted().body(new VinylFutureImportJobStartDTO(
            jobId,
            "/importar/vinylfuture/jobs/" + jobId
        ));
    }

    private VinylFutureValidationSession createValidationSession(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Archivo vacío");
        }
        try {
            byte[] bytes = file.getBytes();
            InvoiceParseResult parseResult = pdfParser.parseInvoiceWithDiagnostics(bytes);
            ParsedInvoice invoice = parseResult.invoice();
            pedidoService.verificarFacturaVinylFutureImportable(invoice.numeroFactura());
            String validationId = UUID.randomUUID().toString();
            VinylFutureInvoiceValidationDTO validation = buildValidation(parseResult)
                .withValidationId(validationId);
            return new VinylFutureValidationSession(
                bytes,
                file.getOriginalFilename(),
                parseResult,
                validation,
                Instant.now()
            );
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "No se pudo leer el PDF: " + ex.getMessage(),
                ex
            );
        }
    }

    private void cleanupValidations() {
        Instant cutoff = Instant.now().minus(VALIDATION_TTL);
        vinylFutureValidations.entrySet().removeIf(entry -> entry.getValue().createdAt().isBefore(cutoff));
    }

    private void cleanupValidationOverflow() {
        if (vinylFutureValidations.size() <= MAX_VALIDATIONS) return;
        vinylFutureValidations.values().stream()
            .sorted(java.util.Comparator.comparing(VinylFutureValidationSession::createdAt))
            .limit(vinylFutureValidations.size() - MAX_VALIDATIONS)
            .map(session -> session.validation().validationId())
            .toList()
            .forEach(vinylFutureValidations::remove);
    }

    @GetMapping("/vinylfuture/jobs/{jobId}")
    public ResponseEntity<VinylFutureImportJobDTO> obtenerJobVinylFuture(@PathVariable String jobId) {
        VinylFutureJobState job = vinylFutureJobs.get(jobId);
        if (job == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Importación VinylFuture no encontrada: " + jobId);
        }
        return ResponseEntity.ok(job.toDto());
    }

    @PostMapping("/vinylfuture/manual/buscar")
    public ResponseEntity<VinylFutureManualPreviewDTO> buscarProductoVinylFuture(
            @RequestBody VinylFutureManualSearchRequestDTO request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Ingresá un enlace de Vinyl Future.");
        }
        return ResponseEntity.ok(manualImportService.search(request.url(), request.pendingItemId()));
    }

    @PostMapping("/vinylfuture/manual/{previewId}/confirmar")
    public ResponseEntity<VinylFutureManualImportResultDTO> confirmarProductoVinylFuture(
            @PathVariable String previewId,
            @RequestBody(required = false) VinylFutureManualConfirmRequestDTO request) {
        Integer quantity = request == null ? null : request.quantity();
        return ResponseEntity.ok(manualImportService.confirm(previewId, quantity));
    }

    @GetMapping("/vinylfuture/manual/pendientes")
    public ResponseEntity<List<VinylFuturePendingItemDTO>> listarPendientesVinylFuture() {
        return ResponseEntity.ok(manualImportService.listPendingItems());
    }

    @GetMapping("/vinylfuture/manual/{previewId}/portada")
    public ResponseEntity<Resource> descargarPortadaVinylFuture(@PathVariable String previewId) throws IOException {
        Resource resource = manualImportService.cover(previewId);
        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"portada-vinylfuture.jpg\"")
            .contentType(MediaType.parseMediaType(manualImportService.coverContentType(previewId)))
            .body(resource);
    }

    @GetMapping("/vinylfuture/manual/{previewId}/zip")
    public ResponseEntity<StreamingResponseBody> descargarZipProductoVinylFuture(@PathVariable String previewId) {
        try {
            Path zipPath = manualImportService.buildSingleZip(previewId);
            return streamZipResponse(zipPath, "VinylFuture_Producto", true);
        } catch (Exception ex) {
            log.warn("No se pudo generar el ZIP individual Vinyl Future {}: {}", previewId, ex.getMessage());
            return errorResponse(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "No se pudo generar el archivo ZIP del producto."
            );
        }
    }

    private void runVinylFutureJob(
            VinylFutureJobState job,
            VinylFutureValidationSession session,
            boolean partialImport) {
        try {
            job.markRunning("Leyendo factura");
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            ImportProcessingResult result = tx.execute(status -> {
                try {
                    return processImport(session, job, partialImport);
                } catch (IOException ex) {
                    throw new IllegalArgumentException("No se pudo leer el PDF: " + ex.getMessage(), ex);
                }
            });
            if (result == null) {
                throw new IllegalStateException("No se pudo completar la importación");
            }
            job.updateStep("Generando archivo ZIP", 92);
            String csv = csvExport.buildCsv(result.searchResults());
            String zipRootName = buildZipRootName(result.invoice());
            Path zipPath = null;
            String zipStatus = "DISPONIBLE";
            try {
                zipPath = zipBundle.buildZip(csv, result.pageDataMap(), zipRootName);
                job.updateStep("ZIP listo para descargar", 98);
            } catch (Exception zipError) {
                zipStatus = "FALLIDO";
                job.addWarning("No se pudo generar el archivo ZIP. La importación al catálogo sí fue guardada.");
                log.error("No se pudo generar el ZIP del job VinylFuture {}: {}",
                    job.jobId, zipError.getMessage(), zipError);
            }
            String importId = importBatchService.store(csv, result.pageDataMap(), zipRootName, zipPath);
            VinylFutureImportSummaryDTO summary = result.summary()
                .withImportId(importId)
                .withZipStatus(zipStatus);
            job.complete(summary);
        } catch (Exception ex) {
            log.error("Falló job VinylFuture {}: {}", job.jobId, ex.getMessage(), ex);
            job.fail(safeUserError(ex));
            try {
                pedidoService.marcarImportacionVinylFutureFallida(session.parseResult().invoice().numeroFactura());
            } catch (Exception statusError) {
                log.error("No se pudo marcar la factura fallida {}", job.jobId, statusError);
            }
        }
    }

    /**
     * Secondary export flow. It keeps the historical CSV/assets ZIP available on demand.
     */
    @PostMapping("/vinylfuture-csv")
    @Transactional
    public ResponseEntity<StreamingResponseBody> procesarFactura(@RequestParam MultipartFile file) {
        ImportProcessingResult result;
        try {
            VinylFutureValidationSession session = createValidationSession(file);
            if (session.validation().requiresReview()) {
                return errorResponse(
                    HttpStatus.CONFLICT,
                    "Se detectaron problemas en la factura. Revisá la validación antes de continuar."
                );
            }
            result = processImport(session, null, false);
        } catch (IllegalArgumentException ex) {
            return errorResponse(HttpStatus.BAD_REQUEST, ex.getMessage());
        } catch (IOException e) {
            return errorResponse(HttpStatus.BAD_REQUEST, "No se pudo leer el PDF: " + e.getMessage());
        }

        return buildZipResponse(
            csvExport.buildCsv(result.searchResults()),
            result.pageDataMap(),
            buildZipRootName(result.invoice())
        );
    }

    @GetMapping("/vinylfuture/{importId}/zip")
    @Transactional(readOnly = true)
    public ResponseEntity<StreamingResponseBody> exportarZipDesdeImport(@PathVariable String importId) {
        log.info("Solicitud ZIP VinylFuture importId={}", importId);
        VinylFutureImportBatchService.ImportBatch batch = importBatchService.find(importId)
            .orElseThrow(() -> new ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "No se encontró la importación solicitada. Volvé a procesar el PDF."
            ));
        log.info("Batch VinylFuture encontrado importId={}, csvBytes={}, products={}",
            importId,
            batch.csv() != null ? batch.csv().getBytes(StandardCharsets.UTF_8).length : 0,
            batch.pageDataMap() != null ? batch.pageDataMap().size() : 0);
        if (batch.zipPath() != null && Files.isRegularFile(batch.zipPath())) {
            return streamZipResponse(batch.zipPath(), batch.zipRootName(), false);
        }
        return buildZipResponse(batch.csv(), batch.pageDataMap(), batch.zipRootName());
    }

    private ResponseEntity<StreamingResponseBody> buildZipResponse(
            String csv,
            Map<InvoiceItem, Optional<VinylPageData>> pageDataMap,
            String zipRootName) {
        Path zipPath;
        try {
            zipPath = zipBundle.buildZip(csv, pageDataMap, zipRootName);
        } catch (Exception e) {
            log.error("Error al construir el ZIP: {}", e.getMessage(), e);
            return errorResponse(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "Error al generar el archivo: " + e.getMessage()
            );
        }
        return streamZipResponse(zipPath, zipRootName, true);
    }

    private ResponseEntity<StreamingResponseBody> streamZipResponse(
            Path zipPath,
            String zipRootName,
            boolean deleteAfterDownload) {
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        String filename = sanitizeFilename(firstNonBlank(zipRootName, "VinylFuture_Invoice_" + timestamp)) + ".zip";

        long zipSize;
        try {
            zipSize = Files.size(zipPath);
            log.info("ZIP generado: {} bytes.", zipSize);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(zipPath);
            } catch (IOException cleanupError) {
                log.warn("No se pudo limpiar el ZIP temporal: {}", cleanupError.getMessage());
            }
            return errorResponse(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "No se pudo preparar el archivo generado"
            );
        }

        StreamingResponseBody body = outputStream -> {
            try {
                Files.copy(zipPath, outputStream);
            } finally {
                if (deleteAfterDownload) {
                    Files.deleteIfExists(zipPath);
                }
            }
        };

        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
            .contentType(MediaType.parseMediaType("application/zip"))
            .contentLength(zipSize)
            .body(body);
    }

    private ImportProcessingResult processImport(
            VinylFutureValidationSession session,
            VinylFutureJobState job,
            boolean partialImport) throws IOException {
        byte[] bytes = session.pdfBytes();
        String filename = session.filename();
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("Archivo vacío");
        }

        log.info("Recibido PDF '{}' ({} bytes). Iniciando importación al catálogo.",
            filename, bytes.length);
        ParsedInvoice invoice = session.parseResult().invoice();
        Pedido pedido = pedidoService.persistirVinylFuture(
            bytes,
            filename,
            invoice,
            session.parseResult().sourceRows(),
            partialImport || session.validation().requiresReview()
        );
        List<InvoiceItem> invoiceItems = invoice.items();
        if (job != null) {
            job.setInvoice(invoice);
            job.setItems(invoiceItems);
            job.updateStep("Validando productos", 15);
        }
        java.util.Set<String> importedIdentities = pedidoService.identidadesVinylFutureImportadas(pedido.getIdPedido());
        List<InvoiceItem> items = mergeExactRepeatedRows(invoiceItems, job).stream()
            .filter(item -> !importedIdentities.contains(
                vinylFutureIdentityNormalizer.normalize(item.codigoCatalogo())
            ))
            .toList();

        long searchStarted = System.nanoTime();
        if (job != null) job.updateStep("Buscando metadatos", 25);
        Map<InvoiceItem, Optional<String>> searchResults = parallelMap(items, vinylFutureSearch::buscar);
        long found = searchResults.values().stream().filter(Optional::isPresent).count();
        log.info("Búsqueda completada en {} ms. {}/{} ítems encontrados en Vinyl Future.",
            elapsedMillis(searchStarted), found, items.size());

        long scrapeStarted = System.nanoTime();
        if (job != null) job.updateStep("Buscando metadatos", 35);
        Map<InvoiceItem, Optional<VinylPageData>> pageDataMap = parallelMap(
            items,
            item -> searchResults.getOrDefault(item, Optional.empty())
                .flatMap(url -> vinylFutureScraper.scrape(url)
                    .filter(page -> strongMatch(item, page, url))
                    .or(() -> {
                        String reason = "Metadata ambigua o débil para " + itemReference(item);
                        log.warn("{} url={}", reason, url);
                        if (job != null) job.warnItem(item, reason);
                        return Optional.empty();
                    })),
            (item, pageData, processed, total) -> log.info(
                "VinylFuture product page processed {}/{}: item='{}', found={}",
                processed,
                total,
                itemReference(item),
                pageData.isPresent()
            )
        );
        log.info("Scraping completado en {} ms.", elapsedMillis(scrapeStarted));

        long assetsStarted = System.nanoTime();
        if (job != null) job.updateStep("Descargando portadas", 50);
        int coversFound = (int) pageDataMap.values().stream()
            .flatMap(Optional::stream)
            .filter(page -> !blank(page.frontImageUrl()))
            .count();
        int mp3Found = (int) pageDataMap.values().stream()
            .flatMap(Optional::stream)
            .flatMap(page -> page.tracks() == null ? java.util.stream.Stream.empty() : page.tracks().stream())
            .filter(track -> !blank(track.mp3Url()))
            .count();
        int youtubeFound = (int) pageDataMap.values().stream()
            .flatMap(Optional::stream)
            .flatMap(page -> page.tracks() == null ? java.util.stream.Stream.empty() : page.tracks().stream())
            .filter(track -> !blank(track.youtubeUrl()))
            .count();

        if (job != null) job.updateStep("Descargando audios", 60);
        AssetProcessingResult assetResult = storeAssetsWithProgress(pageDataMap);
        pageDataMap = assetResult.pageDataMap();
        log.info("Assets Vinyl Future procesados en {} ms.", elapsedMillis(assetsStarted));

        if (job != null) job.updateStep("Guardando en catálogo", 72);
        List<Disco> imported = new ArrayList<>();
        int skippedDuplicates = 0;
        int qrEntriesCreated = 0;
        int importedCopies = 0;
        int failedImportCopies = 0;
        for (Map.Entry<InvoiceItem, Optional<VinylPageData>> entry : pageDataMap.entrySet()) {
            InvoiceItem item = entry.getKey();
            Optional<VinylPageData> pageData = entry.getValue();
            String catalogCode = pageData.map(VinylPageData::code)
                .filter(value -> !value.isBlank())
                .orElse(item.codigoCatalogo());
            try {
                int purchasedQuantity = item.cantidad() != null ? item.cantidad() : 1;
                VinylFutureCatalogStockService.Resolution catalogResult = catalogStockService.addStock(
                    catalogCode,
                    purchasedQuantity,
                    () -> buildDisco(item, pageData.orElse(null), catalogCode, invoice),
                    existing -> mergeDisco(existing, item, pageData.orElse(null), catalogCode, invoice)
                );
                Disco disco = catalogResult.disco();
                boolean existing = catalogResult.status() == VinylFutureCatalogStockService.ProductStatus.EXISTING;
                qrEntriesCreated += catalogResult.addedCopies();
                Disco savedDisco = disco;
                pageData.ifPresent(page ->
                    audioPreviewService.guardarDesdeTracks(savedDisco.getIdDisco(), page.tracks()));
                preVentaCodeMatcher.linkPendingPreSales(disco);
                pedidoService.marcarProductoVinylFutureImportado(
                    pedido.getIdPedido(), catalogCode, disco
                );
                imported.add(disco);
                importedCopies += purchasedQuantity;
                if (existing && job != null) {
                    skippedDuplicates++;
                    job.addWarning("Stock actualizado sobre disco existente: " + itemReference(item)
                        + " +" + purchasedQuantity + " copia(s)");
                }
                if (job != null) job.successItem(item);
                int mp3Count = pageData.map(page -> (int) safeTracks(page).stream()
                    .filter(track -> !blank(track.mp3Url()))
                    .count()).orElse(0);
                int youtubeCount = pageData.map(page -> (int) safeTracks(page).stream()
                    .filter(track -> !blank(track.youtubeUrl()))
                    .count()).orElse(0);
                log.info(
                    "Vinyl Future importado: title='{} - {}', sourceUrl='{}', cover={}, mp3Previews={}, youtubeLinks={}, dbUpdated=true",
                    disco.getArtista(),
                    disco.getAlbum(),
                    pageData.map(VinylPageData::sourceUrl).orElse(null),
                    pageData.map(page -> !blank(page.frontImageUrl())).orElse(false),
                    mp3Count,
                    youtubeCount
                );
            } catch (Exception ex) {
                failedImportCopies += item.cantidad() != null ? item.cantidad() : 1;
                if (job != null) job.errorItem(item, safeUserError(ex));
                throw new IllegalStateException(
                    "No se pudo completar la importación: falló el guardado de " + catalogCode
                        + ". No se guardaron cambios de catálogo de este intento. Podés reintentar cuando se resuelva el problema.", ex);
            }
        }

        if (job != null) job.updateStep("Creando códigos QR", 84);
        if (!imported.isEmpty()) {
            try {
                shippingOrderService.crearDesdeImport(imported, items, invoice.total());
                log.info("ShippingOrder creada con {} ítems.", imported.size());
            } catch (Exception ex) {
                log.warn("No se pudo crear ShippingOrder: {}", ex.getMessage());
            }
        }

        Map<InvoiceItem, Optional<VinylPageData>> finalPageDataMap = pageDataMap;
        List<String> failedLinks = items.stream()
            .filter(item -> searchResults.getOrDefault(item, Optional.empty()).isEmpty()
                || finalPageDataMap.getOrDefault(item, Optional.empty()).isEmpty())
            .map(item -> firstNonBlank(
                item.codigoCatalogo(), item.artista() + " - " + item.album()))
            .distinct()
            .toList();

        int validationPendingCopies = session.validation().pendingPhysicalQuantity();
        int totalPendingCopies = validationPendingCopies + failedImportCopies;
        boolean completedPartially = session.validation().requiresReview() || failedImportCopies > 0;
        pedidoService.finalizarImportacionVinylFuture(pedido.getIdPedido(), completedPartially);
        VinylFutureImportSummaryDTO summary = new VinylFutureImportSummaryDTO(
            null,
            invoiceItems.size(),
            imported.size(),
            coversFound,
            assetResult.coversDownloaded(),
            mp3Found,
            assetResult.mp3Downloaded(),
            youtubeFound,
            qrEntriesCreated,
            assetResult.failedMediaDownloads(),
            failedLinks.size(),
            skippedDuplicates,
            0,
            failedLinks,
            invoice.numeroFactura(),
            invoice.cantidadTotalPdf(),
            importedCopies,
            totalPendingCopies,
            session.validation().unparsedRows(),
            completedPartially,
            "PENDIENTE"
        );
        log.info(
            "Resumen Vinyl Future: detectados={}, importados={}, portadasEncontradas={}, portadasDescargadas={}, "
                + "mp3Encontrados={}, mp3Descargados={}, mediaFallida={}, youtube={}, qr={}, fallidos={}, duplicados={}, rateLimit={}",
            summary.recordsDetected(), summary.recordsImported(), summary.coversFound(),
            summary.coversDownloaded(), summary.mp3PreviewsFound(), summary.mp3Downloaded(),
            summary.failedMediaDownloads(), summary.youtubeLinksFound(), summary.qrEntriesCreated(),
            summary.failedLinks(), summary.skippedDuplicates(), summary.rateLimitFailures()
        );
        return new ImportProcessingResult(invoice, summary, searchResults, pageDataMap);
    }

    private Disco buildDisco(InvoiceItem item, VinylPageData page, String catalogCode, ParsedInvoice invoice) {
        String format = page != null ? firstNonBlank(page.format(), item.formato()) : item.formato();
        java.math.BigDecimal cost = item.precioUnitario() != null
            ? item.precioUnitario()
            : (page != null ? page.purchasePrice() : null);
        CatalogPricingService.PricingResult pricing =
            catalogPricingService.calculate(cost, item.cantidad(), format);

        Disco disco = new Disco();
        disco.setArtista(page != null ? firstNonBlank(page.artist(), item.artista()) : item.artista());
        disco.setAlbum(page != null ? firstNonBlank(page.title(), item.album()) : item.album());
        disco.setCodigoInterno(catalogCode);
        disco.setEstado(EstadoDisco.DISPONIBLE);
        disco.setCodigoQr(UUID.randomUUID().toString());
        disco.setProcedencia(ImportMetadataNormalizer.SOURCE_FUTURE);
        disco.setTipoDisco(parseFormat(format));
        disco.setCondicion(parseCondition(page != null ? page.condition() : null));
        disco.setCantidadCopias(item.cantidad() != null ? item.cantidad() : 1);
        disco.setCosto(cost);
        disco.setCostoMoneda("EUR");
        disco.setFormato(format);
        disco.setNumeroFacturaCompra(invoice.numeroFactura());
        disco.setFechaFacturaCompra(invoice.fechaFactura());
        disco.setPrecioVenta(pricing != null ? pricing.finalPriceUyu() : null);
        disco.setPricingMode(PricingMode.AUTO);
        if (page != null) {
            disco.setSelloDiscografico(page.label());
            disco.setGenero(page.genre());
            disco.setEstilo(page.style());
            disco.setAnio(page.year());
            disco.setPais(page.country());
            disco.setDescripcion(page.description());
            disco.setImagenUrl(page.frontImageUrl());
            disco.setDiscogsUrl(page.sourceUrl());
            if (!safeTracks(page).isEmpty()) {
                disco.setTracklist(safeTracks(page).stream()
                    .map(track -> firstNonBlank(track.label(), "") + " "
                        + firstNonBlank(track.name(), "Track"))
                    .map(String::strip)
                    .collect(Collectors.joining("\n")));
            }
        }
        return disco;
    }

    private Disco mergeDisco(Disco disco, InvoiceItem item, VinylPageData page, String catalogCode, ParsedInvoice invoice) {
        String format = firstNonBlank(page != null ? page.format() : null, item.formato(), disco.getFormato());
        java.math.BigDecimal cost = item.precioUnitario() != null
            ? item.precioUnitario()
            : (page != null ? page.purchasePrice() : null);
        disco.setCodigoInterno(firstNonBlank(disco.getCodigoInterno(), catalogCode));
        disco.setArtista(firstNonBlank(disco.getArtista(), page != null ? page.artist() : null, item.artista()));
        disco.setAlbum(firstNonBlank(disco.getAlbum(), page != null ? page.title() : null, item.album()));
        disco.setEstado(EstadoDisco.DISPONIBLE);
        disco.setProcedencia(firstNonBlank(
            ImportMetadataNormalizer.normalizeSource(disco.getProcedencia()),
            ImportMetadataNormalizer.SOURCE_FUTURE
        ));
        if (blank(disco.getCodigoQr())) {
            disco.setCodigoQr(UUID.randomUUID().toString());
        }
        if (disco.getTipoDisco() == null) {
            disco.setTipoDisco(parseFormat(format));
        }
        if (disco.getCondicion() == null) {
            disco.setCondicion(parseCondition(page != null ? page.condition() : null));
        }
        if (disco.getCosto() == null) {
            disco.setCosto(cost);
        }
        disco.setCostoMoneda(firstNonBlank(disco.getCostoMoneda(), "EUR"));
        disco.setFormato(firstNonBlank(disco.getFormato(), format));
        disco.setNumeroFacturaCompra(invoice.numeroFactura());
        disco.setFechaFacturaCompra(invoice.fechaFactura());
        if (disco.getPrecioVenta() == null && cost != null) {
            CatalogPricingService.PricingResult pricing =
                catalogPricingService.calculate(cost, item.cantidad(), format);
            disco.setPrecioVenta(pricing != null ? pricing.finalPriceUyu() : null);
            disco.setPricingMode(PricingMode.AUTO);
        }
        if (page != null) {
            disco.setSelloDiscografico(firstNonBlank(disco.getSelloDiscografico(), page.label()));
            disco.setGenero(firstNonBlank(disco.getGenero(), page.genre()));
            disco.setEstilo(firstNonBlank(disco.getEstilo(), page.style()));
            if (disco.getAnio() == null) {
                disco.setAnio(page.year());
            }
            disco.setPais(firstNonBlank(disco.getPais(), page.country()));
            disco.setDescripcion(firstNonBlank(disco.getDescripcion(), page.description()));
            disco.setImagenUrl(firstNonBlank(disco.getImagenUrl(), page.frontImageUrl()));
            disco.setDiscogsUrl(firstNonBlank(disco.getDiscogsUrl(), page.sourceUrl()));
            if (blank(disco.getTracklist()) && !safeTracks(page).isEmpty()) {
                disco.setTracklist(safeTracks(page).stream()
                    .map(track -> firstNonBlank(track.label(), "") + " "
                        + firstNonBlank(track.name(), "Track"))
                    .map(String::strip)
                    .collect(Collectors.joining("\n")));
            }
        }
        return disco;
    }

    private List<InvoiceItem> mergeExactRepeatedRows(List<InvoiceItem> items, VinylFutureJobState job) {
        Map<String, InvoiceItem> merged = new LinkedHashMap<>();
        Map<String, Integer> counts = new HashMap<>();
        for (InvoiceItem item : items) {
            String key = mergeKey(item);
            InvoiceItem existing = merged.get(key);
            if (existing == null) {
                merged.put(key, item);
                counts.put(key, 1);
                continue;
            }
            int quantity = safeQuantity(existing) + safeQuantity(item);
            java.math.BigDecimal subtotal = nvl(existing.subtotal()).add(nvl(item.subtotal()));
            merged.put(key, new InvoiceItem(
                existing.codigoCatalogo(),
                existing.artista(),
                existing.album(),
                existing.formato(),
                existing.precioUnitario(),
                quantity,
                subtotal
            ));
            counts.put(key, counts.getOrDefault(key, 1) + 1);
        }
        counts.forEach((key, count) -> {
            if (count > 1 && job != null) {
                InvoiceItem item = merged.get(key);
                job.addWarning("Fila repetida combinada: " + itemReference(item)
                    + " x" + count + " filas, cantidad total " + item.cantidad());
            }
        });
        return List.copyOf(merged.values());
    }

    private String mergeKey(InvoiceItem item) {
        return firstNonBlank(vinylFutureIdentityNormalizer.normalize(item.codigoCatalogo()), "") + "|"
            + normalize(item.artista()) + "|"
            + normalize(item.album()) + "|"
            + (item.precioUnitario() == null ? "" : item.precioUnitario().stripTrailingZeros().toPlainString());
    }

    private int safeQuantity(InvoiceItem item) {
        return item.cantidad() == null ? 0 : item.cantidad();
    }

    private java.math.BigDecimal nvl(java.math.BigDecimal value) {
        return value == null ? java.math.BigDecimal.ZERO : value;
    }

    private boolean strongMatch(InvoiceItem item, VinylPageData page, String sourceUrl) {
        String code = vinylFutureIdentityNormalizer.normalize(item.codigoCatalogo());
        String pageCode = vinylFutureIdentityNormalizer.normalize(page.code());
        if (code != null) {
            String decodedUrl = sourceUrl == null ? "" : java.net.URLDecoder.decode(sourceUrl, StandardCharsets.UTF_8);
            String normalizedUrl = normalize(decodedUrl);
            String normalizedCode = normalize(item.codigoCatalogo());
            boolean codeMatch = code.equals(pageCode)
                || (" " + normalizedUrl + " ").contains(" " + normalizedCode + " ")
                || normalizedUrl.replace(" ", "").contains(normalizedCode.replace(" ", ""));
            if (!codeMatch) return false;

            boolean pageMetadataMatch = textPairMatches(
                item.artista(), item.album(), page.artist(), page.title()
            );
            if (!blank(page.artist()) && !blank(page.title())) {
                return code.equals(pageCode) && pageMetadataMatch;
            }
            boolean urlMetadataMatch = tokenCoverage(item.artista(), normalizedUrl) >= 0.5
                && (tokenCoverage(item.album(), normalizedUrl) >= 0.5
                    || normalizedUrl.replace(" ", "").contains(normalize(item.album()).replace(" ", "")));
            return pageMetadataMatch || urlMetadataMatch;
        }
        return textPairMatches(item.artista(), item.album(), page.artist(), page.title());
    }

    private boolean textPairMatches(String artistValue, String albumValue, String pageArtistValue, String pageTitleValue) {
        String artist = normalize(artistValue);
        String album = normalize(albumValue);
        String pageArtist = normalize(pageArtistValue);
        String pageTitle = normalize(pageTitleValue);
        return !artist.isBlank() && !album.isBlank()
            && !pageArtist.isBlank() && !pageTitle.isBlank()
            && (pageArtist.contains(artist) || artist.contains(pageArtist))
            && (pageTitle.contains(album) || album.contains(pageTitle));
    }

    private double tokenCoverage(String expectedValue, String normalizedCandidate) {
        List<String> tokens = java.util.Arrays.stream(normalize(expectedValue).split("\\s+"))
            .filter(token -> !token.isBlank())
            .distinct()
            .toList();
        if (tokens.isEmpty()) return 0;
        long matches = tokens.stream()
            .filter(token -> (" " + normalizedCandidate + " ").contains(" " + token + " "))
            .count();
        return (double) matches / tokens.size();
    }

    private String normalize(String value) {
        if (value == null) return "";
        return Normalizer.normalize(value, Normalizer.Form.NFD)
            .replaceAll("\\p{M}", "")
            .replaceAll("[^\\p{L}\\p{N}]+", " ")
            .trim()
            .toLowerCase(java.util.Locale.ROOT);
    }

    private String buildZipRootName(ParsedInvoice invoice) {
        String suffix = firstNonBlank(
            sanitizeFilename(invoice.numeroFactura()),
            invoice.fechaFactura() != null ? invoice.fechaFactura().format(DateTimeFormatter.ISO_DATE) : null,
            LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        );
        return "VinylFuture_Invoice_" + suffix;
    }

    private String sanitizeFilename(String value) {
        if (value == null || value.isBlank()) {
            return "sin-datos";
        }
        String sanitized = value.replaceAll("[/\\\\:*?\"<>|]", "_")
            .replaceAll("\\s+", "_")
            .strip();
        return sanitized.isBlank() ? "sin-datos" : sanitized;
    }

    private TipoDisco parseFormat(String value) {
        if (blank(value)) return TipoDisco.VINILO;
        String normalized = value.toUpperCase(java.util.Locale.ROOT);
        if (normalized.contains("CD")) return TipoDisco.CD;
        if (normalized.contains("CASSETTE") || normalized.contains("TAPE")) return TipoDisco.CASSETTE;
        if (normalized.contains("DIGITAL")) return TipoDisco.DIGITAL;
        return TipoDisco.VINILO;
    }

    private CondicionDisco parseCondition(String value) {
        if (blank(value)) return CondicionDisco.NUEVO;
        String normalized = value.toUpperCase(java.util.Locale.ROOT);
        return normalized.contains("USED") || normalized.contains("USADO")
            ? CondicionDisco.USADO
            : CondicionDisco.NUEVO;
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private List<TrackInfo> safeTracks(VinylPageData page) {
        return page.tracks() == null ? List.of() : page.tracks();
    }

    private record ImportProcessingResult(
        ParsedInvoice invoice,
        VinylFutureImportSummaryDTO summary,
        Map<InvoiceItem, Optional<String>> searchResults,
        Map<InvoiceItem, Optional<VinylPageData>> pageDataMap
    ) {}

    private record VinylFutureValidationSession(
        byte[] pdfBytes,
        String filename,
        InvoiceParseResult parseResult,
        VinylFutureInvoiceValidationDTO validation,
        Instant createdAt
    ) {}

    private record AssetProcessingResult(
        Map<InvoiceItem, Optional<VinylPageData>> pageDataMap,
        int coversDownloaded,
        int mp3Downloaded,
        int failedMediaDownloads
    ) {}

    private class VinylFutureJobState {
        private final String jobId;
        private final LocalDateTime createdAt = LocalDateTime.now();
        private LocalDateTime startedAt;
        private LocalDateTime completedAt;
        private VinylFutureImportJobStatus status = VinylFutureImportJobStatus.PENDING;
        private int progressPercent;
        private String currentStep;
        private String invoiceNumber;
        private java.time.LocalDate invoiceDate;
        private Integer totalItems;
        private Integer totalQuantity;
        private int processedItems;
        private int successCount;
        private int failedCount;
        private int skippedCount;
        private String importId;
        private VinylFutureImportSummaryDTO summary;
        private final List<String> warnings = Collections.synchronizedList(new ArrayList<>());
        private final List<String> errors = Collections.synchronizedList(new ArrayList<>());
        private final List<VinylFutureImportJobItemDTO> items = Collections.synchronizedList(new ArrayList<>());
        private final List<InvoiceSourceRowDTO> sourceRows = Collections.synchronizedList(new ArrayList<>());

        private VinylFutureJobState(String jobId) {
            this.jobId = jobId;
        }

        private synchronized void markRunning(String step) {
            status = VinylFutureImportJobStatus.RUNNING;
            startedAt = LocalDateTime.now();
            currentStep = step;
            progressPercent = Math.max(progressPercent, 5);
        }

        private synchronized void updateStep(String step, int progress) {
            currentStep = step;
            progressPercent = Math.max(progressPercent, Math.min(progress, 99));
        }

        private synchronized void setInvoice(ParsedInvoice invoice) {
            invoiceNumber = invoice.numeroFactura();
            invoiceDate = invoice.fechaFactura();
            if (totalItems == null) totalItems = invoice.items().size();
            if (totalQuantity == null) {
                totalQuantity = invoice.items().stream()
                    .map(InvoiceItem::cantidad)
                    .filter(java.util.Objects::nonNull)
                    .mapToInt(Integer::intValue)
                    .sum();
            }
        }

        private synchronized void setValidation(VinylFutureInvoiceValidationDTO validation) {
            invoiceNumber = validation.invoiceNumber();
            invoiceDate = validation.invoiceDate();
            totalItems = validation.detectedSourceRows();
            totalQuantity = validation.declaredQuantity();
            sourceRows.clear();
            sourceRows.addAll(validation.sourceRows());
            warnings.addAll(validation.warnings());
        }

        private synchronized void setItems(List<InvoiceItem> invoiceItems) {
            items.clear();
            for (int index = 0; index < invoiceItems.size(); index++) {
                items.add(VinylFutureImportJobItemDTO.fromInvoiceItem(index + 1, invoiceItems.get(index)));
            }
        }

        private void addWarning(String warning) {
            if (warning != null && !warning.isBlank()) warnings.add(warning);
        }

        private void warnItem(InvoiceItem item, String warning) {
            addWarning(warning);
            updateMatchingItem(item, dto -> dto.addWarning(warning).withStatus("WARNING"));
        }

        private void successItem(InvoiceItem item) {
            processedItems++;
            successCount++;
            updateMatchingItem(item, dto -> dto.withStatus("IMPORTED"));
        }

        private void skipItem(InvoiceItem item, String warning) {
            processedItems++;
            skippedCount++;
            addWarning(warning);
            updateMatchingItem(item, dto -> dto.addWarning(warning).withStatus("SKIPPED"));
        }

        private void errorItem(InvoiceItem item, String error) {
            processedItems++;
            failedCount++;
            String message = error == null || error.isBlank() ? "Error importando producto" : error;
            errors.add(message);
            updateMatchingItem(item, dto -> dto.addError(message));
        }

        private synchronized void complete(VinylFutureImportSummaryDTO completedSummary) {
            summary = completedSummary;
            importId = completedSummary.importId();
            status = errors.isEmpty() && warnings.isEmpty()
                ? VinylFutureImportJobStatus.COMPLETED
                : VinylFutureImportJobStatus.COMPLETED_WITH_ERRORS;
            currentStep = completedSummary.partialImport()
                ? "Importación completada con elementos pendientes"
                : (status == VinylFutureImportJobStatus.COMPLETED ? "Completado" : "Completado con advertencias");
            progressPercent = 100;
            completedAt = LocalDateTime.now();
        }

        private synchronized void fail(String error) {
            String message = error == null || error.isBlank() ? "Falló la importación" : error;
            errors.add(0, message);
            status = VinylFutureImportJobStatus.FAILED;
            currentStep = "Falló la importación";
            completedAt = LocalDateTime.now();
            progressPercent = Math.max(progressPercent, 100);
        }

        private synchronized VinylFutureImportJobDTO toDto() {
            return new VinylFutureImportJobDTO(
                jobId,
                "VINYL_FUTURE",
                status,
                createdAt,
                startedAt,
                completedAt,
                progressPercent,
                currentStep,
                invoiceNumber,
                invoiceDate,
                totalItems,
                totalQuantity,
                processedItems,
                successCount,
                failedCount,
                skippedCount,
                importId,
                summary,
                List.copyOf(warnings),
                List.copyOf(errors),
                List.copyOf(items),
                List.copyOf(sourceRows)
            );
        }

        private synchronized void updateMatchingItem(
                InvoiceItem item,
                java.util.function.Function<VinylFutureImportJobItemDTO, VinylFutureImportJobItemDTO> updater) {
            for (int index = 0; index < items.size(); index++) {
                VinylFutureImportJobItemDTO dto = items.get(index);
                if (matchesDto(dto, item)) {
                    items.set(index, updater.apply(dto));
                }
            }
        }

        private boolean matchesDto(VinylFutureImportJobItemDTO dto, InvoiceItem item) {
            return normalize(dto.codigoCatalogo()).equals(normalize(item.codigoCatalogo()))
                && normalize(dto.artista()).equals(normalize(item.artista()))
                && normalize(dto.album()).equals(normalize(item.album()))
                && java.util.Objects.equals(dto.unitCostEur(), item.precioUnitario());
        }
    }

    private <T> Map<InvoiceItem, T> parallelMap(
            List<InvoiceItem> items,
            Function<InvoiceItem, T> operation) {
        return parallelMap(items, operation, null);
    }

    private <T> Map<InvoiceItem, T> parallelMap(
            List<InvoiceItem> items,
            Function<InvoiceItem, T> operation,
            ProgressLogger<T> progressLogger) {
        AtomicInteger processed = new AtomicInteger();
        int total = items.size();
        Map<InvoiceItem, CompletableFuture<T>> futures = items.stream()
            .collect(Collectors.toMap(
                Function.identity(),
                item -> CompletableFuture.supplyAsync(() -> {
                    T result = operation.apply(item);
                    if (progressLogger != null) {
                        progressLogger.log(item, result, processed.incrementAndGet(), total);
                    }
                    return result;
                }, importPool),
                (first, ignored) -> first,
                LinkedHashMap::new
            ));

        Map<InvoiceItem, T> results = new LinkedHashMap<>();
        futures.forEach((item, future) -> results.put(item, future.join()));
        return results;
    }

    private AssetProcessingResult storeAssetsWithProgress(
            Map<InvoiceItem, Optional<VinylPageData>> pageDataMap) {
        int totalProducts = (int) pageDataMap.values().stream().flatMap(Optional::stream).count();
        if (totalProducts == 0) {
            log.info("Assets Vinyl Future: no hay productos con metadata para descargar.");
            return new AssetProcessingResult(pageDataMap, 0, 0, 0);
        }

        AtomicInteger productsProcessed = new AtomicInteger();
        AtomicInteger coversDownloaded = new AtomicInteger();
        AtomicInteger mp3Downloaded = new AtomicInteger();
        AtomicInteger failedMediaDownloads = new AtomicInteger();
        log.info("Assets Vinyl Future: iniciando descarga persistente de media para {} productos.", totalProducts);

        Map<InvoiceItem, CompletableFuture<Optional<VinylFutureAssetService.AssetStoreResult>>> futures =
            pageDataMap.entrySet().stream()
                .collect(Collectors.toMap(
                    Map.Entry::getKey,
                    entry -> CompletableFuture.supplyAsync(() -> entry.getValue().map(page ->
                        vinylFutureAssetService.storeAssetsWithResult(entry.getKey(), page)
                    ), importPool),
                    (first, ignored) -> first,
                    LinkedHashMap::new
                ));

        Map<InvoiceItem, Optional<VinylPageData>> results = new LinkedHashMap<>();
        futures.forEach((item, future) -> {
            Optional<VinylFutureAssetService.AssetStoreResult> storeResult = future.join();
            storeResult.ifPresent(result -> {
                coversDownloaded.addAndGet(result.coversDownloaded());
                mp3Downloaded.addAndGet(result.mp3Downloaded());
                failedMediaDownloads.addAndGet(result.failedMediaDownloads());
                int processed = productsProcessed.incrementAndGet();
                log.info(
                    "VinylFuture media processed {}/{}: item='{}', coversDownloaded={}, mp3FilesDownloaded={}, failedMediaDownloads={}, totals[covers={}, mp3={}, failed={}]",
                    processed,
                    totalProducts,
                    itemReference(item),
                    result.coversDownloaded(),
                    result.mp3Downloaded(),
                    result.failedMediaDownloads(),
                    coversDownloaded.get(),
                    mp3Downloaded.get(),
                    failedMediaDownloads.get()
                );
            });
            results.put(item, storeResult.map(VinylFutureAssetService.AssetStoreResult::page));
        });

        log.info(
            "Assets Vinyl Future finalizados: productsProcessed={}, coversDownloaded={}, mp3FilesDownloaded={}, failedMediaDownloads={}",
            productsProcessed.get(),
            coversDownloaded.get(),
            mp3Downloaded.get(),
            failedMediaDownloads.get()
        );
        return new AssetProcessingResult(
            results,
            coversDownloaded.get(),
            mp3Downloaded.get(),
            failedMediaDownloads.get()
        );
    }

    private long elapsedMillis(long startedAt) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
    }

    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }

    private String itemReference(InvoiceItem item) {
        return firstNonBlank(item.codigoCatalogo(), item.artista() + " - " + item.album());
    }

    private VinylFutureInvoiceValidationDTO buildValidation(InvoiceParseResult parseResult) {
        ParsedInvoice invoice = parseResult.invoice();
        int parsedQuantity = invoice.items().stream()
            .map(InvoiceItem::cantidad)
            .filter(java.util.Objects::nonNull)
            .mapToInt(Integer::intValue)
            .sum();
        int unparsedRows = (int) parseResult.sourceRows().stream()
            .filter(row -> row.parsedItem() == null)
            .count();
        int estimatedPending = parseResult.sourceRows().stream()
            .filter(row -> row.parsedItem() == null)
            .map(InvoiceSourceRowDTO::estimatedQuantity)
            .filter(java.util.Objects::nonNull)
            .mapToInt(Integer::intValue)
            .sum();
        Integer declared = invoice.cantidadTotalPdf();
        int discrepancy = declared == null ? 0 : Math.abs(declared - parsedQuantity);
        int pendingQuantity = Math.max(discrepancy, estimatedPending);
        boolean consistent = declared != null
            && declared == parsedQuantity
            && unparsedRows == 0
            && parseResult.errors().isEmpty();

        List<InvoiceProductConsolidationDTO> consolidations = buildConsolidations(parseResult.sourceRows());
        return new VinylFutureInvoiceValidationDTO(
            null,
            invoice.numeroFactura(),
            invoice.fechaFactura(),
            declared,
            parseResult.sourceRows().size(),
            invoice.items().size(),
            unparsedRows,
            parsedQuantity,
            pendingQuantity,
            consistent,
            parseResult.warnings(),
            parseResult.errors(),
            parseResult.sourceRows(),
            consolidations
        );
    }

    private List<InvoiceProductConsolidationDTO> buildConsolidations(List<InvoiceSourceRowDTO> rows) {
        Map<String, List<InvoiceSourceRowDTO>> grouped = rows.stream()
            .filter(row -> row.parsedItem() != null)
            .collect(Collectors.groupingBy(
                row -> mergeKey(row.parsedItem()),
                LinkedHashMap::new,
                Collectors.toList()
            ));
        List<InvoiceProductConsolidationDTO> result = new ArrayList<>();
        for (List<InvoiceSourceRowDTO> group : grouped.values()) {
            InvoiceItem item = group.getFirst().parsedItem();
            result.add(new InvoiceProductConsolidationDTO(
                item.codigoCatalogo(),
                item.artista(),
                item.album(),
                group.stream().map(InvoiceSourceRowDTO::sourceRowNumber).toList(),
                group.stream().map(row -> safeQuantity(row.parsedItem())).toList(),
                group.stream().mapToInt(row -> safeQuantity(row.parsedItem())).sum()
            ));
        }
        return List.copyOf(result);
    }

    private String safeUserError(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getMessage() != null
                && current.getMessage().startsWith(current.getCause().getClass().getName())) {
            current = current.getCause();
        }
        String message = current.getMessage();
        if (message != null && (message.startsWith("La factura ")
                || message.startsWith("Esta factura ")
                || message.startsWith("Archivo vacío")
                || message.startsWith("No se pudo leer el PDF")
                || message.startsWith("No se pudo completar la importación"))) {
            return message;
        }
        return "Ocurrió un error inesperado durante la importación.";
    }

    @GetMapping("/vinylfuture/discos/{idDisco}/media-validation")
    @Transactional(readOnly = true)
    public ResponseEntity<Map<String, Object>> validarMediaDisco(@PathVariable Long idDisco) {
        Disco disco = discoRepository.findById(idDisco)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Disco no encontrado"));
        List<String> missingFiles = new ArrayList<>();
        List<String> badUrls = new ArrayList<>();
        validateMediaUrl("cover", disco.getImagenUrl(), missingFiles, badUrls);
        for (AudioPreviewDTO preview : audioPreviewService.listarPorDisco(idDisco)) {
            validateMediaUrl(
                "audio " + firstNonBlank(preview.trackPosition(), preview.trackName(), String.valueOf(preview.id())),
                preview.audioUrl(),
                missingFiles,
                badUrls
            );
        }
        return ResponseEntity.ok(Map.of(
            "idDisco", idDisco,
            "codigoInterno", disco.getCodigoInterno(),
            "valid", missingFiles.isEmpty() && badUrls.isEmpty(),
            "missingFiles", missingFiles,
            "badUrls", badUrls
        ));
    }

    private void validateMediaUrl(
            String label,
            String url,
            List<String> missingFiles,
            List<String> badUrls) {
        if (blank(url)) return;
        Path path = vinylFutureAssetService.localPath(url);
        if (path == null) {
            badUrls.add(label + ": " + url);
            return;
        }
        if (!Files.isRegularFile(path)) {
            missingFiles.add(label + ": " + path);
        }
    }

    @GetMapping("/vinylfuture/media/{*filename}")
    public ResponseEntity<Resource> vinylFutureMedia(@PathVariable String filename) throws IOException {
        filename = decodeMediaPath(filename);
        Resource resource = vinylFutureAssetService.load(filename);
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType(vinylFutureAssetService.contentType(filename)))
            .body(resource);
    }

    private String decodeMediaPath(String path) {
        return path.startsWith("/") ? path.substring(1) : path;
    }

    @PreDestroy
    void shutdownImportPool() {
        importPool.shutdown();
    }

    private ResponseEntity<StreamingResponseBody> errorResponse(HttpStatus status, String message) {
        byte[] payload = message.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        StreamingResponseBody body = outputStream -> outputStream.write(payload);
        return ResponseEntity.status(status)
            .contentType(MediaType.TEXT_PLAIN)
            .contentLength(payload.length)
            .body(body);
    }

    @FunctionalInterface
    private interface ProgressLogger<T> {
        void log(InvoiceItem item, T result, int processed, int total);
    }
}
