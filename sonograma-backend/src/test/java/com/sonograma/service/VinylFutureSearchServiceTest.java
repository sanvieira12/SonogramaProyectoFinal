package com.sonograma.service;

import com.sonograma.dto.InvoiceItem;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class VinylFutureSearchServiceTest {

    private final VinylFutureSearchService service = new VinylFutureSearchService();

    @Test
    void usesVerifiedConfiguredUrlForExactSupplierCode() throws Exception {
        var field = VinylFutureSearchService.class.getDeclaredField("productUrlOverrides");
        field.setAccessible(true);
        field.set(service, "RM_SERIES.2=https://www.vinylfuture.com/Ricky_Montanari_RM_SERIES2_RM_SERIES2_Vinyl__1214939/lang_es");
        assertThat(service.buscar(item("RM_SERIES.2", "Ricky Montanari", "RM_SERIES2")))
            .contains("https://www.vinylfuture.com/Ricky_Montanari_RM_SERIES2_RM_SERIES2_Vinyl__1214939");
        assertThat(service.configuredProductUrl(item("RM_SERIES2", "Other", "Other"))).isEmpty();
        field.set(service, "RM_SERIES.2=https://evil.example/file");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.buscar(item("RM_SERIES.2", "Ricky Montanari", "RM_SERIES2")))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsAnOlderProductThatReusesTheSameCatalogueCode() {
        InvoiceItem item = item("SDT002", "Das Firmament", "Malware Bizarre");

        assertThat(service.bestCandidate(item, List.of(
            "https://www.deejay.de/Various_Various_Artist_%232_SDT002_Vinyl__245802"
        ))).isEmpty();
    }

    @Test
    void selectsTheCandidateWhoseCodeArtistAndTitleAgree() {
        InvoiceItem item = item("DST001", "DUST", "The Spirit");

        assertThat(service.bestCandidate(item, List.of(
            "https://www.deejay.de/Furz_Ali_Demir_Reykjavik_4am_DST001_Vinyl__981655",
            "https://www.deejay.de/DUST_The_Spirit_DST001_Vinyl__1266377"
        ))).contains("https://www.deejay.de/DUST_The_Spirit_DST001_Vinyl__1266377");
    }

    @Test
    void extractsSupplierProductLinksFromReaderMarkdown() {
        String markdown = """
            [DUST](https://www.deejay.de/DUST_The_Spirit_DST001_Vinyl__1266377)
            [not a product](https://www.deejay.de/DUST)
            """;

        assertThat(service.extractProductLinks(markdown)).containsExactly(
            "https://www.deejay.de/DUST_The_Spirit_DST001_Vinyl__1266377"
        );
    }

    @Test
    void acceptsSupplierUrlsThatRemovePunctuationFromTheCatalogueCode() {
        InvoiceItem item = item("GT9.02", "Dojo Zone/Brian Topham/Nulek", "GT9.02");

        assertThat(service.bestCandidate(item, List.of(
            "https://www.deejay.de/Dojo_Zone_Brian_Topham_Nulek_GT902_GT902_Vinyl__1251241"
        ))).isPresent();
    }

    private InvoiceItem item(String code, String artist, String title) {
        return new InvoiceItem(code, artist, title, "12inch", BigDecimal.TEN, 1, null);
    }
}
