package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.api.profile.ProfileOffer;
import java.util.List;

/**
 * Current creation scope, separate from accepted receipts.
 * @hidden
 */
public record ParentView(String scope, long revision, List<ProfileOffer> offers, ReadCut readCut, String coverage) {
    /**
     * Copies the profile offers available at the observed parent-scope revision.
     *
     * @param scope exact parent creation scope
     * @param revision authority revision of this observation
     * @param offers profiles offered for new Sessions at this cut
     * @param readCut revision, permission view and observation time
     * @param coverage declared completeness of this parent observation
     */
    public ParentView {
        offers = List.copyOf(offers);
    }
}
