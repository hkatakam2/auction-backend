package com.flashdrop.api;

import com.flashdrop.api.controller.dto.AvailabilityItemRequest;
import com.flashdrop.api.controller.dto.AvailabilityItemResponse;
import com.flashdrop.api.controller.dto.AvailabilityRequest;
import com.flashdrop.api.controller.dto.AvailabilityResponse;
import com.flashdrop.api.repository.AvailabilityRepository;
import com.flashdrop.api.service.AvailabilityService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class AvailabilityServiceBatchingTest {

    @Test
    @SuppressWarnings("unchecked")
    void checkAvailabilityBatches25UuidItemsIntoSingleRepositoryCallAndPreservesOrder() {
        AvailabilityRepository repository = mock(AvailabilityRepository.class);
        AvailabilityService service = new AvailabilityService(repository);

        List<UUID> uuids = new ArrayList<>(25);
        List<AvailabilityItemRequest> items = new ArrayList<>(25);
        Map<String, Integer> dbResult = new HashMap<>();

        for (int i = 0; i < 25; i++) {
            UUID skuId = UUID.randomUUID();
            uuids.add(skuId);
            // Include a duplicate SKU on the last item to verify deduplication & order preservation
            UUID effectiveId = (i == 24) ? uuids.get(0) : skuId;
            items.add(new AvailabilityItemRequest(effectiveId.toString(), i + 1));

            // Leave index 5 and index 17 missing from DB results
            if (i != 5 && i != 17 && i != 24) {
                dbResult.put(effectiveId.toString(), (i % 2 == 0) ? 50 : 1);
            }
        }

        when(repository.findAvailableQuantitiesByWarehouseAndSkuIds(eq("WH-07"), any()))
                .thenReturn(dbResult);

        AvailabilityResponse response = service.checkAvailability(new AvailabilityRequest("WH-07", items));

        ArgumentCaptor<Collection<UUID>> skuIdsCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(repository, times(1)).findAvailableQuantitiesByWarehouseAndSkuIds(eq("WH-07"), skuIdsCaptor.capture());
        verify(repository, times(0)).findAvailableQuantitiesByWarehouseAndSkuCodes(any(), any());
        verifyNoMoreInteractions(repository);

        assertThat(skuIdsCaptor.getValue()).hasSize(24);
        assertThat(response.warehouseId()).isEqualTo("WH-07");
        assertThat(response.items()).hasSize(25);

        for (int i = 0; i < 25; i++) {
            AvailabilityItemResponse actual = response.items().get(i);
            AvailabilityItemRequest expectedReq = items.get(i);
            assertThat(actual.skuId()).isEqualTo(expectedReq.skuId());
            assertThat(actual.requestedQty()).isEqualTo(expectedReq.requestedQty());

            if (i == 5 || i == 17) {
                assertThat(actual.availableQty()).isZero();
                assertThat(actual.inStock()).isFalse();
            } else if (i == 24) {
                // Duplicates uuids.get(0) which has availableQty=50, requestedQty=25
                assertThat(actual.availableQty()).isEqualTo(50);
                assertThat(actual.inStock()).isTrue();
            } else if (i % 2 == 0) {
                assertThat(actual.availableQty()).isEqualTo(50);
                assertThat(actual.inStock()).isTrue();
            } else {
                assertThat(actual.availableQty()).isEqualTo(1);
                assertThat(actual.inStock()).isEqualTo(1 >= expectedReq.requestedQty());
            }
        }
    }
}
