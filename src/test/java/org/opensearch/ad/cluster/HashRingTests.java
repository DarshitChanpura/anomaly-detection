/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * The OpenSearch Contributors require contributions made to
 * this file be licensed under the Apache-2.0 license or a
 * compatible open source license.
 *
 * Modifications Copyright OpenSearch Contributors. See
 * GitHub history for details.
 */

package org.opensearch.ad.cluster;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyMap;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.opensearch.ad.settings.AnomalyDetectorSettings.AD_COOLDOWN_MINUTES;

import java.net.UnknownHostException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.junit.Before;
import org.opensearch.Build;
import org.opensearch.OpenSearchSecurityException;
import org.opensearch.Version;
import org.opensearch.action.admin.cluster.node.info.NodeInfo;
import org.opensearch.action.admin.cluster.node.info.NodesInfoResponse;
import org.opensearch.action.admin.cluster.node.info.PluginsAndModules;
import org.opensearch.ad.ADUnitTestCase;
import org.opensearch.ad.constant.ADCommonName;
import org.opensearch.ad.ml.ADModelManager;
import org.opensearch.cluster.ClusterName;
import org.opensearch.cluster.node.DiscoveryNode;
import org.opensearch.cluster.node.DiscoveryNodes;
import org.opensearch.cluster.service.ClusterService;
import org.opensearch.common.settings.ClusterSettings;
import org.opensearch.common.settings.Settings;
import org.opensearch.common.unit.TimeValue;
import org.opensearch.common.util.concurrent.ThreadContext;
import org.opensearch.commons.ConfigConstants;
import org.opensearch.core.action.ActionListener;
import org.opensearch.plugins.PluginInfo;
import org.opensearch.test.MockLogAppender;
import org.opensearch.threadpool.ThreadPool;
import org.opensearch.timeseries.TestHelpers;
import org.opensearch.timeseries.cluster.ADDataMigrator;
import org.opensearch.timeseries.cluster.HashRing;
import org.opensearch.timeseries.constant.CommonName;
import org.opensearch.timeseries.util.DiscoveryNodeFilterer;
import org.opensearch.transport.client.AdminClient;
import org.opensearch.transport.client.Client;
import org.opensearch.transport.client.ClusterAdminClient;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

public class HashRingTests extends ADUnitTestCase {

    private ClusterService clusterService;
    private DiscoveryNodeFilterer nodeFilter;
    private Settings settings;
    private Clock clock;
    private Client client;
    private ClusterAdminClient clusterAdminClient;
    private AdminClient adminClient;
    private ADDataMigrator dataMigrator;
    private HashRing hashRing;
    private DiscoveryNodes.Delta delta;
    private String localNodeId;
    private String newNodeId;
    private String warmNodeId;
    private DiscoveryNode localNode;
    private DiscoveryNode newNode;
    private DiscoveryNode warmNode;
    private ADModelManager modelManager;

    @Override
    @Before
    public void setUp() throws Exception {
        super.setUp();

        localNodeId = "localNode";
        localNode = createNode(localNodeId, "127.0.0.1", 9200, emptyMap());
        newNodeId = "newNode";
        newNode = createNode(newNodeId, "127.0.0.2", 9201, emptyMap());
        warmNodeId = "warmNode";
        warmNode = createNode(warmNodeId, "127.0.0.3", 9202, ImmutableMap.of(CommonName.BOX_TYPE_KEY, CommonName.WARM_BOX_TYPE));

        settings = Settings.builder().put(AD_COOLDOWN_MINUTES.getKey(), TimeValue.timeValueSeconds(5)).build();
        ClusterSettings clusterSettings = clusterSetting(settings, AD_COOLDOWN_MINUTES);
        clusterService = spy(new ClusterService(settings, clusterSettings, mock(ThreadPool.class), null));

        nodeFilter = spy(new DiscoveryNodeFilterer(clusterService));
        client = mock(Client.class);
        dataMigrator = mock(ADDataMigrator.class);

        clock = mock(Clock.class);
        when(clock.millis()).thenReturn(700000L);

        delta = mock(DiscoveryNodes.Delta.class);

        adminClient = mock(AdminClient.class);
        when(client.admin()).thenReturn(adminClient);
        clusterAdminClient = mock(ClusterAdminClient.class);
        when(adminClient.cluster()).thenReturn(clusterAdminClient);

        String modelId = "123_model_threshold";
        modelManager = mock(ADModelManager.class);
        doAnswer(invocation -> {
            Set<String> res = new HashSet<>();
            res.add(modelId);
            return res;
        }).when(modelManager).getAllModelIds();

        hashRing = spy(newRing());
    }

    public void testGetOwningNodeWithEmptyResult() throws UnknownHostException {
        DiscoveryNode node1 = createNode(Integer.toString(1), "127.0.0.4", 9204, emptyMap());
        doReturn(node1).when(clusterService).localNode();

        Optional<DiscoveryNode> node = hashRing.getOwningNodeWithSameLocalVersionForRealtime("http-latency-rcf-1");
        assertFalse(node.isPresent());
    }

    public void testGetOwningNode() throws UnknownHostException {
        List<DiscoveryNode> addedNodes = setupNodeDelta();

        // Add first node,
        hashRing.buildCircles(delta, ActionListener.wrap(r -> {
            Optional<DiscoveryNode> node = hashRing.getOwningNodeWithSameLocalVersionForRealtime("http-latency-rcf-1");
            assertTrue(node.isPresent());
            assertTrue(asList(newNodeId, localNodeId).contains(node.get().getId()));
            DiscoveryNode[] nodesWithSameLocalAdVersion = hashRing.getNodesWithSameLocalVersion();
            Set<String> nodesWithSameLocalAdVersionIds = new HashSet<>();
            for (DiscoveryNode n : nodesWithSameLocalAdVersion) {
                nodesWithSameLocalAdVersionIds.add(n.getId());
            }
            assertFalse("Should not build warm node into hash ring", nodesWithSameLocalAdVersionIds.contains(warmNodeId));
            assertEquals("Wrong hash ring size", 2, nodesWithSameLocalAdVersion.length);
            assertEquals(
                "Wrong hash ring size for historical analysis",
                2,
                hashRing.getNodesWithSameVersion(Version.V_2_1_0, false).size()
            );
            // Circles for realtime AD will change as it's eligible to build for when its empty
            assertEquals("Wrong hash ring size for realtime AD", 2, hashRing.getNodesWithSameVersion(Version.V_2_1_0, true).size());
        }, e -> {
            logger.error("building hash ring failed", e);
            assertFalse("Build hash ring failed", true);
        }));

        // Second new node joins cluster, test realtime circles will not update.
        String newNodeId2 = "newNode2";
        DiscoveryNode newNode2 = createNode(newNodeId2, "127.0.0.4", 9200, emptyMap());
        addedNodes.add(newNode2);
        when(delta.addedNodes()).thenReturn(addedNodes);
        setupClusterAdminClient(localNode, newNode, newNode2);
        hashRing.buildCircles(delta, ActionListener.wrap(r -> {
            assertEquals(
                "Wrong hash ring size for historical analysis",
                3,
                hashRing.getNodesWithSameVersion(Version.V_2_1_0, false).size()
            );
            // Circles for realtime AD will not change as it's eligible to rebuild
            assertEquals("Wrong hash ring size for realtime AD", 2, hashRing.getNodesWithSameVersion(Version.V_2_1_0, true).size());
        }, e -> {
            logger.error("building hash ring failed", e);

            assertFalse("Build hash ring failed", true);
        }));

        // Mock it's eligible to rebuild circles for realtime AD, then add new node. Realtime circles should change.
        when(hashRing.eligibleToRebuildCirclesForRealtimeAD()).thenReturn(true);
        String newNodeId3 = "newNode3";
        DiscoveryNode newNode3 = createNode(newNodeId3, "127.0.0.5", 9200, emptyMap());
        addedNodes.add(newNode3);
        when(delta.addedNodes()).thenReturn(addedNodes);
        setupClusterAdminClient(localNode, newNode, newNode2, newNode3);
        hashRing.buildCircles(delta, ActionListener.wrap(r -> {
            assertEquals(
                "Wrong hash ring size for historical analysis",
                4,
                hashRing.getNodesWithSameVersion(Version.V_2_1_0, false).size()
            );
            assertEquals("Wrong hash ring size for realtime AD", 4, hashRing.getNodesWithSameVersion(Version.V_2_1_0, true).size());
        }, e -> {
            logger.error("building hash ring failed", e);
            assertFalse("Failed to build hash ring", true);
        }));
    }

    public void testGetAllEligibleDataNodesWithKnownAdVersionAndGetNodeByAddress() {
        setupNodeDelta();
        hashRing.getAllEligibleDataNodesWithKnownVersion(nodes -> {
            assertEquals("Wrong hash ring size for historical analysis", 2, nodes.length);
            Optional<DiscoveryNode> node = hashRing.getNodeByAddress(newNode.getAddress());
            assertTrue(node.isPresent());
            assertEquals(newNodeId, node.get().getId());
        }, ActionListener.wrap(r -> {}, e -> { assertFalse("Failed to build hash ring", true); }));
    }

    public void testBuildAndGetOwningNodeWithSameLocalAdVersion() {
        setupNodeDelta();
        hashRing
            .buildAndGetOwningNodeWithSameLocalVersion(
                "testModelId",
                node -> { assertTrue(node.isPresent()); },
                ActionListener.wrap(r -> {}, e -> {
                    assertFalse("Failed to build hash ring", true);
                })
            );
    }

    /**
     * At node start the security plugin refuses node info until it is initialized. The failed build releases the build
     * lock and leaves the ring not built, so the next caller builds it.
     */
    public void testBuildAfterSecurityNotInitializedSucceedsOnTheNextCall() {
        setupNodeDelta();
        AtomicInteger nodesInfoCalls = new AtomicInteger();
        doAnswer(invocation -> {
            ActionListener<NodesInfoResponse> listener = invocation.getArgument(1);
            if (nodesInfoCalls.incrementAndGet() == 1) {
                listener.onFailure(new OpenSearchSecurityException("OpenSearch Security not initialized."));
            } else {
                listener.onResponse(nodesInfoResponse(localNode, newNode));
            }
            return null;
        }).when(clusterAdminClient).nodesInfo(any(), any());

        AtomicReference<Exception> firstFailure = new AtomicReference<>();
        hashRing.buildCircles(ActionListener.wrap(r -> fail("the first build must fail"), firstFailure::set));
        assertTrue(firstFailure.get() instanceof OpenSearchSecurityException);
        assertFalse("the ring is not built after the failure", hashRing.isHashRingInited());

        AtomicReference<DiscoveryNode[]> nodes = new AtomicReference<>();
        hashRing
            .getAllEligibleDataNodesWithKnownVersion(nodes::set, ActionListener.wrap(r -> {}, e -> fail("the second build failed: " + e)));
        assertEquals("the failed build released the build lock, so the second call read node info", 2, nodesInfoCalls.get());
        assertTrue("the second call builds the ring", hashRing.isHashRingInited());
        assertEquals(2, nodes.get().length);
    }

    /**
     * A caller that finds the ring missing a node reads node info as the plugin, and gets the eligible nodes back in its
     * own context.
     */
    public void testEligibleNodesReadNodeInfoAsThePluginAndAnswerInTheCallersContext() {
        ThreadContext threadContext = new ThreadContext(Settings.EMPTY);
        ThreadPool threadPool = mock(ThreadPool.class);
        when(threadPool.getThreadContext()).thenReturn(threadContext);
        when(client.threadPool()).thenReturn(threadPool);
        HashRing ring = newRing();
        doReturn(localNode).when(clusterService).localNode();
        doReturn(new DiscoveryNode[] { localNode }).when(nodeFilter).getEligibleDataNodes();
        doReturn(new DiscoveryNode[] { localNode }).when(nodeFilter).getAllNodes();
        AtomicReference<String> userAtNodesInfo = new AtomicReference<>("not read");
        doAnswer(invocation -> {
            userAtNodesInfo.set(threadContext.getTransient(ConfigConstants.OPENSEARCH_SECURITY_USER_INFO_THREAD_CONTEXT));
            ActionListener<NodesInfoResponse> listener = invocation.getArgument(1);
            listener.onResponse(nodesInfoResponse(localNode));
            return null;
        }).when(clusterAdminClient).nodesInfo(any(), any());

        String caller = "reader||anomaly_read_access";
        threadContext.putTransient(ConfigConstants.OPENSEARCH_SECURITY_USER_INFO_THREAD_CONTEXT, caller);
        AtomicReference<DiscoveryNode[]> nodes = new AtomicReference<>();
        AtomicReference<String> userInConsumer = new AtomicReference<>();
        ring.getAllEligibleDataNodesWithKnownVersion(found -> {
            nodes.set(found);
            userInConsumer.set(threadContext.getTransient(ConfigConstants.OPENSEARCH_SECURITY_USER_INFO_THREAD_CONTEXT));
        }, ActionListener.wrap(r -> {}, e -> fail("the build failed: " + e)));

        assertNull("node info is not read as the caller", userAtNodesInfo.get());
        assertArrayEquals(new DiscoveryNode[] { localNode }, nodes.get());
        assertEquals("the consumer runs in the caller's context", caller, userInConsumer.get());
    }

    private HashRing newRing() {
        return new HashRing(
            nodeFilter,
            clock,
            settings,
            TestHelpers.delegatingPluginClient(client),
            clusterService,
            dataMigrator,
            modelManager
        );
    }

    /** At node start the refused node info is logged once, as a warning without a stack trace, and not as an error. */
    public void testSecurityNotInitializedIsLoggedOnceAsAWarning() throws Exception {
        setupNodeDelta();
        doAnswer(invocation -> {
            ActionListener<NodesInfoResponse> listener = invocation.getArgument(1);
            listener.onFailure(new OpenSearchSecurityException("OpenSearch Security not initialized."));
            return null;
        }).when(clusterAdminClient).nodesInfo(any(), any());

        List<LogEvent> events = Collections.synchronizedList(new ArrayList<>());
        try (MockLogAppender appender = MockLogAppender.createForLoggers(LogManager.getLogger(HashRing.class))) {
            appender.addExpectation(new MockLogAppender.LoggingExpectation() {
                @Override
                public void match(LogEvent event) {
                    events.add(event.toImmutable());
                }

                @Override
                public void assertMatched() {}
            });
            // The real time rebuild is a caller that also gets the failure
            hashRing.addNodeChangeEvent();
            hashRing.buildCirclesForRealtime();
        }

        List<LogEvent> warnings = events.stream().filter(e -> e.getLevel() == Level.WARN).toList();
        assertEquals("one warning: " + warnings, 1, warnings.size());
        assertNull("the warning has no stack trace", warnings.get(0).getThrown());
        assertTrue(warnings.get(0).getMessage().getFormattedMessage().contains("until security is initialized"));
        assertTrue("no error is logged: " + events, events.stream().noneMatch(e -> e.getLevel() == Level.ERROR));
    }

    private NodesInfoResponse nodesInfoResponse(DiscoveryNode... nodes) {
        List<NodeInfo> nodeInfos = new ArrayList<>();
        for (DiscoveryNode node : nodes) {
            nodeInfos.add(createNodeInfo(node, "2.1.0.0"));
        }
        return new NodesInfoResponse(ClusterName.DEFAULT, nodeInfos, ImmutableList.of());
    }

    private List<DiscoveryNode> setupNodeDelta() {
        List<DiscoveryNode> addedNodes = new ArrayList<>();
        addedNodes.add(newNode);

        List<DiscoveryNode> removedNodes = asList();

        when(delta.removed()).thenReturn(false);
        when(delta.added()).thenReturn(true);
        when(delta.removedNodes()).thenReturn(removedNodes);
        when(delta.addedNodes()).thenReturn(addedNodes);

        doReturn(localNode).when(clusterService).localNode();
        setupClusterAdminClient(localNode, newNode, warmNode);

        doReturn(new DiscoveryNode[] { localNode, newNode }).when(nodeFilter).getEligibleDataNodes();
        doReturn(new DiscoveryNode[] { localNode, newNode, warmNode }).when(nodeFilter).getAllNodes();
        return addedNodes;
    }

    private void setupClusterAdminClient(DiscoveryNode... nodes) {
        doAnswer(invocation -> {
            ActionListener<NodesInfoResponse> listener = invocation.getArgument(1);
            listener.onResponse(nodesInfoResponse(nodes));
            return null;
        }).when(clusterAdminClient).nodesInfo(any(), any());
    }

    private NodeInfo createNodeInfo(DiscoveryNode node, String version) {
        List<PluginInfo> plugins = new ArrayList<>();
        plugins
            .add(
                new PluginInfo(
                    ADCommonName.AD_PLUGIN_NAME,
                    randomAlphaOfLengthBetween(3, 10),
                    version,
                    Version.CURRENT,
                    "1.8",
                    randomAlphaOfLengthBetween(3, 10),
                    randomAlphaOfLengthBetween(3, 10),
                    ImmutableList.of(),
                    randomBoolean()
                )
            );
        List<PluginInfo> modules = new ArrayList<>();
        modules.addAll(plugins);
        PluginsAndModules pluginsAndModules = new PluginsAndModules(plugins, modules);
        return new NodeInfo(
            Version.CURRENT,
            Build.CURRENT,
            node,
            settings,
            null,
            null,
            null,
            null,
            null,
            null,
            pluginsAndModules,
            null,
            null,
            null,
            null
        );
    }
}
