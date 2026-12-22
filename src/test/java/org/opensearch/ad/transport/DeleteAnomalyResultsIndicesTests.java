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
import org.opensearch.index.query.BoolQueryBuilder;
import org.opensearch.index.query.QueryBuilder;
import org.opensearch.index.query.QueryBuilders;
import org.opensearch.index.query.TermsQueryBuilder;
import org.opensearch.index.reindex.DeleteByQueryAction;
import org.opensearch.index.reindex.DeleteByQueryRequest;
import org.opensearch.security.spi.resources.client.ResourceSharingClient;
import org.opensearch.test.OpenSearchTestCase;
import org.opensearch.threadpool.ThreadPool;
import org.opensearch.timeseries.TestHelpers;
import org.opensearch.timeseries.resources.ResourceSharingClientAccessor;
import org.opensearch.transport.TransportService;
import org.opensearch.transport.client.Client;

public class DeleteAnomalyResultsIndicesTests extends OpenSearchTestCase {

    private Client pluginDelegate;

    @Override
    public void tearDown() throws Exception {
        ResourceSharingClientAccessor.getInstance().setResourceSharingClient(null);
        super.tearDown();
    }

    /** Builds the action with a plugin client whose calls reach {@link #pluginDelegate}. */
    private DeleteAnomalyResultsTransportAction newAction(ThreadContext threadContext) {
        Settings settings = Settings.EMPTY;
        ClusterService clusterService = mock(ClusterService.class);
        when(clusterService.getClusterSettings())
            .thenReturn(
                new ClusterSettings(settings, new HashSet<>(Collections.singletonList(AnomalyDetectorSettings.AD_FILTER_BY_BACKEND_ROLES)))
            );
        ThreadPool threadPool = mock(ThreadPool.class);
        when(threadPool.getThreadContext()).thenReturn(threadContext);
        Client client = mock(Client.class);
        when(client.threadPool()).thenReturn(threadPool);
        pluginDelegate = mock(Client.class);
        when(pluginDelegate.threadPool()).thenReturn(threadPool);
        return new DeleteAnomalyResultsTransportAction(
            mock(TransportService.class),
            mock(ActionFilters.class),
            settings,
            clusterService,
            client,
            TestHelpers.delegatingPluginClient(pluginDelegate)
        );
    }

    private ActionRequest sentDeleteByQuery() {
        ArgumentCaptor<ActionRequest> sent = ArgumentCaptor.forClass(ActionRequest.class);
        verify(pluginDelegate).execute(eq(DeleteByQueryAction.INSTANCE), sent.capture(), any());
        return sent.getValue();
    }

    @SuppressWarnings("unchecked")
    public void testTheDeleteReachesOnlyTheDefaultAnomalyResultIndices() {
        DeleteAnomalyResultsTransportAction action = newAction(new ThreadContext(Settings.EMPTY));

        DeleteByQueryRequest request = new DeleteByQueryRequest("opensearch-forecast-results*", ".opensearch-forecasters");
        action.delete(request, mock(ActionListener.class));

        assertEquals(List.of(ALL_AD_RESULTS_INDEX_PATTERN), List.of(((DeleteByQueryRequest) sentDeleteByQuery()).indices()));
    }

    /** With resource sharing, the delete by query request, not its search request, goes out with the accessible ids. */
    @SuppressWarnings("unchecked")
    public void testWithResourceSharingTheDeleteByQueryRequestIsSent() {
        ResourceSharingClient resourceSharingClient = mock(ResourceSharingClient.class);
        when(resourceSharingClient.isFeatureEnabledForType(AD_RESOURCE_TYPE)).thenReturn(true);
        doAnswer(invocation -> {
            ActionListener<Set<String>> accessible = invocation.getArgument(1);
            accessible.onResponse(Set.of("detector-2"));
            return null;
        }).when(resourceSharingClient).getAccessibleResourceIds(eq(AD_RESOURCE_TYPE), any());
        ResourceSharingClientAccessor.getInstance().setResourceSharingClient(resourceSharingClient);
        ThreadContext threadContext = new ThreadContext(Settings.EMPTY);
        threadContext.putTransient(ConfigConstants.OPENSEARCH_SECURITY_USER_INFO_THREAD_CONTEXT, "alice|odfe|anomaly_full_access");
        DeleteAnomalyResultsTransportAction action = newAction(threadContext);

        DeleteByQueryRequest request = new DeleteByQueryRequest(ALL_AD_RESULTS_INDEX_PATTERN)
            .setQuery(QueryBuilders.termQuery("detector_id", "detector-1"));
        action.delete(request, mock(ActionListener.class));

        ActionRequest sent = sentDeleteByQuery();
        assertTrue("the delete by query request is sent: " + sent, sent instanceof DeleteByQueryRequest);
        QueryBuilder query = ((DeleteByQueryRequest) sent).getSearchRequest().source().query();
        assertTrue("the query is a bool query: " + query, query instanceof BoolQueryBuilder);
        List<QueryBuilder> filters = ((BoolQueryBuilder) query).filter();
        assertTrue(
            "a terms filter on detector_id holds the accessible ids: " + query,
            filters
                .stream()
                .anyMatch(
                    f -> f instanceof TermsQueryBuilder
                        && "detector_id".equals(((TermsQueryBuilder) f).fieldName())
                        && ((TermsQueryBuilder) f).values().equals(List.of("detector-2"))
                )
        );
    }
}
