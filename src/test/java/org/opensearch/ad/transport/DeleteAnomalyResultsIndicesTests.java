/*
 * Copyright OpenSearch Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.opensearch.ad.transport;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.opensearch.ad.constant.ADCommonName.AD_RESOURCE_TYPE;
import static org.opensearch.ad.indices.ADIndexManagement.ALL_AD_RESULTS_INDEX_PATTERN;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.mockito.ArgumentCaptor;
import org.opensearch.action.ActionRequest;
import org.opensearch.action.support.ActionFilters;
import org.opensearch.ad.settings.AnomalyDetectorSettings;
import org.opensearch.cluster.service.ClusterService;
import org.opensearch.common.settings.ClusterSettings;
import org.opensearch.common.settings.Settings;
import org.opensearch.common.util.concurrent.ThreadContext;
import org.opensearch.commons.ConfigConstants;
import org.opensearch.core.action.ActionListener;
import org.opensearch.index.query.QueryBuilders;
import org.opensearch.index.reindex.BulkByScrollResponse;
import org.opensearch.index.reindex.DeleteByQueryAction;
import org.opensearch.index.reindex.DeleteByQueryRequest;
import org.opensearch.security.spi.resources.client.ResourceSharingClient;
import org.opensearch.test.OpenSearchTestCase;
import org.opensearch.threadpool.ThreadPool;
import org.opensearch.timeseries.TestHelpers;
import org.opensearch.timeseries.resources.ResourceSharingClientAccessor;
import org.opensearch.timeseries.util.PluginClient;
import org.opensearch.transport.TransportService;
import org.opensearch.transport.client.Client;

public class DeleteAnomalyResultsIndicesTests extends OpenSearchTestCase {

    /** With resource sharing, the delete by query request, not its search request, goes to the delete by query action. */
    @SuppressWarnings("unchecked")
    public void testWithResourceSharingTheDeleteByQueryRequestIsSent() {
        ResourceSharingClient resourceSharingClient = mock(ResourceSharingClient.class);
        when(resourceSharingClient.isFeatureEnabledForType(AD_RESOURCE_TYPE)).thenReturn(true);
        doAnswer(invocation -> {
            ActionListener<Set<String>> accessible = invocation.getArgument(1);
            accessible.onResponse(Set.of("detector-1"));
            return null;
        }).when(resourceSharingClient).getAccessibleResourceIds(eq(AD_RESOURCE_TYPE), any());
        ResourceSharingClientAccessor.getInstance().setResourceSharingClient(resourceSharingClient);
        try {
            Settings settings = Settings.EMPTY;
            ClusterService clusterService = mock(ClusterService.class);
            when(clusterService.getClusterSettings())
                .thenReturn(
                    new ClusterSettings(
                        settings,
                        new HashSet<>(Collections.singletonList(AnomalyDetectorSettings.AD_FILTER_BY_BACKEND_ROLES))
                    )
                );
            ThreadContext threadContext = new ThreadContext(settings);
            threadContext.putTransient(ConfigConstants.OPENSEARCH_SECURITY_USER_INFO_THREAD_CONTEXT, "alice|odfe|anomaly_full_access");
            ThreadPool threadPool = mock(ThreadPool.class);
            when(threadPool.getThreadContext()).thenReturn(threadContext);
            Client client = mock(Client.class);
            when(client.threadPool()).thenReturn(threadPool);
            Client pluginDelegate = mock(Client.class);
            when(pluginDelegate.threadPool()).thenReturn(threadPool);

            DeleteAnomalyResultsTransportAction action = new DeleteAnomalyResultsTransportAction(
                mock(TransportService.class),
                mock(ActionFilters.class),
                settings,
                clusterService,
                client,
                TestHelpers.delegatingPluginClient(pluginDelegate)
            );
            DeleteByQueryRequest request = new DeleteByQueryRequest(ALL_AD_RESULTS_INDEX_PATTERN)
                .setQuery(QueryBuilders.termQuery("detector_id", "detector-1"));
            action.delete(request, mock(ActionListener.class));

            ArgumentCaptor<ActionRequest> sent = ArgumentCaptor.forClass(ActionRequest.class);
            verify(pluginDelegate).execute(eq(DeleteByQueryAction.INSTANCE), sent.capture(), any());
            assertTrue("the delete by query request is sent: " + sent.getValue(), sent.getValue() instanceof DeleteByQueryRequest);
            String query = ((DeleteByQueryRequest) sent.getValue()).getSearchRequest().source().query().toString();
            assertTrue("the accessible detectors filter the delete: " + query, query.contains("detector-1"));
        } finally {
            ResourceSharingClientAccessor.getInstance().setResourceSharingClient(null);
        }
    }

    public void testTheDeleteReachesOnlyTheDefaultAnomalyResultIndices() {
        Settings settings = Settings.EMPTY;
        ClusterService clusterService = mock(ClusterService.class);
        when(clusterService.getClusterSettings())
            .thenReturn(
                new ClusterSettings(settings, new HashSet<>(Collections.singletonList(AnomalyDetectorSettings.AD_FILTER_BY_BACKEND_ROLES)))
            );
        ThreadPool threadPool = mock(ThreadPool.class);
        when(threadPool.getThreadContext()).thenReturn(new ThreadContext(settings));
        Client client = mock(Client.class);
        when(client.threadPool()).thenReturn(threadPool);
        Client pluginDelegate = mock(Client.class);
        when(pluginDelegate.threadPool()).thenReturn(threadPool);
        PluginClient pluginClient = TestHelpers.delegatingPluginClient(pluginDelegate);

        DeleteAnomalyResultsTransportAction action = new DeleteAnomalyResultsTransportAction(
            mock(TransportService.class),
            mock(ActionFilters.class),
            settings,
            clusterService,
            client,
            pluginClient
        );

        DeleteByQueryRequest request = new DeleteByQueryRequest("opensearch-forecast-results*", ".opensearch-forecasters");
        @SuppressWarnings("unchecked")
        ActionListener<BulkByScrollResponse> listener = mock(ActionListener.class);
        action.delete(request, listener);

        ArgumentCaptor<DeleteByQueryRequest> sent = ArgumentCaptor.forClass(DeleteByQueryRequest.class);
        verify(pluginDelegate).execute(eq(DeleteByQueryAction.INSTANCE), sent.capture(), any());
        assertEquals(List.of(ALL_AD_RESULTS_INDEX_PATTERN), List.of(sent.getValue().indices()));
    }
}
