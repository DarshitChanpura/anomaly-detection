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

import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.opensearch.cluster.node.DiscoveryNodeRole.BUILT_IN_ROLES;
import static org.opensearch.test.ClusterServiceUtils.createClusterService;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.opensearch.OpenSearchSecurityException;
import org.opensearch.Version;
import org.opensearch.cluster.ClusterChangedEvent;
import org.opensearch.cluster.ClusterName;
import org.opensearch.cluster.ClusterState;
import org.opensearch.cluster.block.ClusterBlocks;
import org.opensearch.cluster.node.DiscoveryNode;
import org.opensearch.cluster.node.DiscoveryNodes;
import org.opensearch.cluster.service.ClusterService;
import org.opensearch.core.action.ActionListener;
import org.opensearch.gateway.GatewayService;
import org.opensearch.test.MockLogAppender;
import org.opensearch.timeseries.AbstractTimeSeriesTest;
import org.opensearch.timeseries.cluster.ClusterEventListener;
import org.opensearch.timeseries.cluster.HashRing;
import org.opensearch.timeseries.constant.CommonName;

public class ADClusterEventListenerTests extends AbstractTimeSeriesTest {
    private final String clusterManagerNodeId = "clusterManagerNode";
    private final String dataNode1Id = "dataNode1";
    private final String clusterName = "multi-node-cluster";

    private ClusterService clusterService;
    private ClusterEventListener listener;
    private HashRing hashRing;
    private ClusterState oldClusterState;
    private ClusterState newClusterState;
    private DiscoveryNode clusterManagerNode;
    private DiscoveryNode dataNode1;

    @BeforeClass
    public static void setUpBeforeClass() {
        setUpThreadPool(ADClusterEventListenerTests.class.getSimpleName());
    }

    @AfterClass
    public static void tearDownAfterClass() {
        tearDownThreadPool();
    }

    @Override
    @Before
    public void setUp() throws Exception {
        super.setUp();
        super.setUpLog4jForJUnit(ClusterEventListener.class);
        clusterService = createClusterService(threadPool);
        hashRing = mock(HashRing.class);

        clusterManagerNode = new DiscoveryNode(
            clusterManagerNodeId,
            buildNewFakeTransportAddress(),
            emptyMap(),
            emptySet(),
            Version.CURRENT
        );
        dataNode1 = new DiscoveryNode(dataNode1Id, buildNewFakeTransportAddress(), emptyMap(), BUILT_IN_ROLES, Version.CURRENT);
        oldClusterState = ClusterState
            .builder(new ClusterName(clusterName))
            .nodes(
                new DiscoveryNodes.Builder()
                    .clusterManagerNodeId(clusterManagerNodeId)
                    .localNodeId(clusterManagerNodeId)
                    .add(clusterManagerNode)
            )
            .build();
        newClusterState = ClusterState
            .builder(new ClusterName(clusterName))
            .nodes(
                new DiscoveryNodes.Builder()
                    .clusterManagerNodeId(clusterManagerNodeId)
                    .localNodeId(dataNode1Id)
                    .add(clusterManagerNode)
                    .add(dataNode1)
            )
            .build();

        listener = new ClusterEventListener(clusterService, hashRing);
    }

    @Override
    @After
    public void tearDown() throws Exception {
        clusterService = null;
        hashRing = null;
        oldClusterState = null;
        listener = null;
        super.tearDownLog4jForJUnit();
        super.tearDown();
    }

    public void testUnchangedClusterState() {
        listener.clusterChanged(new ClusterChangedEvent("foo", oldClusterState, oldClusterState));
        assertTrue(!testAppender.containsMessage(ClusterEventListener.NODE_CHANGED_MSG));
    }

    public void testIsWarmNode() {
        HashMap<String, String> attributesForNode1 = new HashMap<>();
        attributesForNode1.put(CommonName.BOX_TYPE_KEY, CommonName.WARM_BOX_TYPE);
        dataNode1 = new DiscoveryNode(dataNode1Id, buildNewFakeTransportAddress(), attributesForNode1, BUILT_IN_ROLES, Version.CURRENT);

        ClusterState warmNodeClusterState = ClusterState
            .builder(new ClusterName(clusterName))
            .nodes(
                new DiscoveryNodes.Builder()
                    .clusterManagerNodeId(clusterManagerNodeId)
                    .localNodeId(dataNode1Id)
                    .add(clusterManagerNode)
                    .add(dataNode1)
            )
            .blocks(ClusterBlocks.builder().addGlobalBlock(GatewayService.STATE_NOT_RECOVERED_BLOCK))
            .build();
        listener.clusterChanged(new ClusterChangedEvent("foo", warmNodeClusterState, oldClusterState));
        assertTrue(testAppender.containsMessage(ClusterEventListener.NOT_RECOVERED_MSG));
    }

    public void testNotRecovered() {
        ClusterState blockedClusterState = ClusterState
            .builder(new ClusterName(clusterName))
            .nodes(
                new DiscoveryNodes.Builder()
                    .clusterManagerNodeId(clusterManagerNodeId)
                    .localNodeId(dataNode1Id)
                    .add(clusterManagerNode)
                    .add(dataNode1)
            )
            .blocks(ClusterBlocks.builder().addGlobalBlock(GatewayService.STATE_NOT_RECOVERED_BLOCK))
            .build();
        listener.clusterChanged(new ClusterChangedEvent("foo", blockedClusterState, oldClusterState));
        assertTrue(testAppender.containsMessage(ClusterEventListener.NOT_RECOVERED_MSG));
    }

    class ListenerRunnable implements Runnable {

        @Override
        public void run() {
            listener.clusterChanged(new ClusterChangedEvent("foo", newClusterState, oldClusterState));
        }
    }

    public void testInProgress() throws InterruptedException {
        final CountDownLatch inProgressLatch = new CountDownLatch(1);
        final CountDownLatch buildCircleLatch = new CountDownLatch(1);
        doAnswer(invocation -> {
            ActionListener<Boolean> listener = invocation.getArgument(1);
            // let 2nd clusterChanged method call start
            inProgressLatch.countDown();
            // wait for 2nd clusterChanged method to finish
            assertTrue("Timed out waiting for 2nd clusterChanged call", buildCircleLatch.await(30, TimeUnit.SECONDS));
            listener.onResponse(true);
            return null;
        }).when(hashRing).buildCircles(any(), any());
        new Thread(new ListenerRunnable()).start();
        assertTrue("Timed out waiting for first clusterChanged to enter in-progress state", inProgressLatch.await(30, TimeUnit.SECONDS));
        listener.clusterChanged(new ClusterChangedEvent("bar", newClusterState, oldClusterState));
        buildCircleLatch.countDown();
        assertTrue(testAppender.containsMessage(ClusterEventListener.IN_PROGRESS_MSG));
    }

    public void testNodeAdded() {
        doAnswer(invocation -> {
            ActionListener<Boolean> listener = invocation.getArgument(1);
            listener.onResponse(true);
            return null;
        }).when(hashRing).buildCircles(any(), any());

        doAnswer(invocation -> Optional.of(clusterManagerNode))
            .when(hashRing)
            .getOwningNodeWithSameLocalVersionForRealtime(any(String.class));

        listener.clusterChanged(new ClusterChangedEvent("foo", newClusterState, oldClusterState));
        assertTrue(testAppender.containsMessage(ClusterEventListener.NODE_CHANGED_MSG));
        assertTrue(testAppender.containsMessage("node removed: false, node added: true"));
    }

    /** A node info failure while security is not initialized is not logged again as an error by the listener. */
    public void testSecurityNotInitializedIsNotLoggedAsAnError() throws Exception {
        OpenSearchSecurityException notInitialized = new OpenSearchSecurityException("OpenSearch Security not initialized.");
        when(hashRing.isHashRingInited()).thenReturn(false);
        doAnswer(invocation -> {
            ActionListener<Boolean> listener = invocation.getArgument(0);
            listener.onFailure(notInitialized);
            return null;
        }).when(hashRing).buildCircles(any(ActionListener.class));
        doAnswer(invocation -> {
            ActionListener<Boolean> listener = invocation.getArgument(1);
            listener.onFailure(notInitialized);
            return null;
        }).when(hashRing).buildCircles(any(DiscoveryNodes.Delta.class), any());

        List<LogEvent> events = Collections.synchronizedList(new ArrayList<>());
        try (MockLogAppender appender = MockLogAppender.createForLoggers(LogManager.getLogger(ClusterEventListener.class))) {
            appender.addExpectation(new MockLogAppender.LoggingExpectation() {
                @Override
                public void match(LogEvent event) {
                    events.add(event.toImmutable());
                }

                @Override
                public void assertMatched() {}
            });
            listener.clusterChanged(new ClusterChangedEvent("foo", newClusterState, oldClusterState));
        }

        verify(hashRing).buildCircles(any(ActionListener.class));
        verify(hashRing).buildCircles(any(DiscoveryNodes.Delta.class), any());
        assertTrue("no error is logged: " + events, events.stream().noneMatch(e -> e.getLevel() == Level.ERROR));
    }

    public void testNodeRemoved() {
        ClusterState twoDataNodeClusterState = ClusterState
            .builder(new ClusterName(clusterName))
            .nodes(
                new DiscoveryNodes.Builder()
                    .clusterManagerNodeId(clusterManagerNodeId)
                    .localNodeId(dataNode1Id)
                    .add(new DiscoveryNode(clusterManagerNodeId, buildNewFakeTransportAddress(), emptyMap(), emptySet(), Version.CURRENT))
                    .add(dataNode1)
                    .add(new DiscoveryNode("dataNode2", buildNewFakeTransportAddress(), emptyMap(), BUILT_IN_ROLES, Version.CURRENT))
            )
            .build();

        listener.clusterChanged(new ClusterChangedEvent("foo", newClusterState, twoDataNodeClusterState));
        assertTrue(testAppender.containsMessage(ClusterEventListener.NODE_CHANGED_MSG));
        assertTrue(testAppender.containsMessage("node removed: true, node added: true"));
    }
}
