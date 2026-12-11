package com.eduapp.backend.it;

import com.eduapp.backend.model.Paper;
import com.eduapp.backend.model.PaperBundle;
import com.eduapp.backend.model.PaperType;
import com.eduapp.backend.repository.PaperBundleRepository;
import com.eduapp.backend.repository.PaperRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The custom-bundle picker filters: text (name or description), paper type, past papers only. */
class PaperPickerSearchIT extends AbstractIntegrationTest {

    @Autowired PaperRepository papers;
    @Autowired PaperBundleRepository bundles;

    @Test
    void filtersByTextTypeAndPastPaper() {
        String tag = "picker-" + UUID.randomUUID();
        PaperBundle past = new PaperBundle();
        past.setName(tag);
        past.setPrice(java.math.BigDecimal.ONE);
        past.setIsPastPaper(true);
        past = bundles.save(past);

        paper(tag + " alpha", null, PaperType.MCQ, past);
        paper(tag + " beta", null, PaperType.ESSAY, null);
        paper("gamma", "described as " + tag, PaperType.MCQ, null);

        assertEquals(3, found(tag, null, false).size(), "name and description both match");
        assertEquals(List.of("gamma", tag + " alpha").stream().sorted().toList(), found(tag, PaperType.MCQ, false));
        assertEquals(List.of(tag + " alpha"), found(tag, null, true));
        assertEquals(List.of(), found(tag, PaperType.ESSAY, true));
    }

    private void paper(String name, String description, PaperType type, PaperBundle bundle) {
        Paper p = new Paper();
        p.setName(name);
        p.setDescription(description);
        p.setType(type);
        if (bundle != null) p.getBundles().add(bundle);
        papers.save(p);
    }

    private List<String> found(String q, PaperType type, boolean pastOnly) {
        return papers.searchForPicker(q, type, pastOnly, PageRequest.of(0, 20))
                .map(Paper::getName).stream().sorted().toList();
    }
}
