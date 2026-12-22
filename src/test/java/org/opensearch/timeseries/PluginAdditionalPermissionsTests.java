/*
 * Copyright OpenSearch Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.opensearch.timeseries;

import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.opensearch.common.settings.Settings;
import org.opensearch.common.xcontent.XContentHelper;
import org.opensearch.common.xcontent.XContentType;
import org.opensearch.indices.SystemIndexDescriptor;
import org.opensearch.test.OpenSearchTestCase;

/** Checks the grants in plugin-additional-permissions.yml that the plugin subject needs. */
public class PluginAdditionalPermissionsTests extends OpenSearchTestCase {

    @SuppressWarnings("unchecked")
    private static List<String> actionsFor(List<Map<String, Object>> indexPermissions, String pattern) {
        return indexPermissions
            .stream()
            .filter(grant -> ((List<String>) grant.get("index_patterns")).contains(pattern))
            .flatMap(grant -> ((List<String>) grant.get("allowed_actions")).stream())
            .toList();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> permissions() throws Exception {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("plugin-additional-permissions.yml")) {
            assertNotNull("the permissions file is packaged", in);
            return XContentHelper.convertToMap(XContentType.YAML.xContent(), in, true);
        }
    }

    @SuppressWarnings("unchecked")
    public void testTheHashRingCanReadNodeInfo() throws Exception {
        List<String> clusterPermissions = (List<String>) permissions().get("cluster_permissions");
        assertTrue("node info is granted: " + clusterPermissions, clusterPermissions.contains("cluster:monitor/nodes/info"));
    }

    /**
     * With plugins.security.system_indices.permission.enabled, a cluster level action on a system index, such as a multi
     * get, needs system:admin/system_index even for the plugin that registered the index.
     */
    @SuppressWarnings("unchecked")
    public void testEveryRegisteredSystemIndexGrantsTheSystemIndexPermission() throws Exception {
        List<Map<String, Object>> indexPermissions = (List<Map<String, Object>>) permissions().get("index_permissions");
        try (TimeSeriesAnalyticsPlugin plugin = new TimeSeriesAnalyticsPlugin()) {
            Collection<SystemIndexDescriptor> descriptors = plugin.getSystemIndexDescriptors(Settings.EMPTY);
            assertFalse(descriptors.isEmpty());
            for (SystemIndexDescriptor descriptor : descriptors) {
                List<String> actions = actionsFor(indexPermissions, descriptor.getIndexPattern());
                assertTrue(
                    descriptor.getIndexPattern() + " grants system:admin/system_index: " + actions,
                    actions.contains("system:admin/system_index")
                );
            }
            // The grant covers the registered system indices and nothing else
            Set<String> granted = indexPermissions
                .stream()
                .filter(grant -> ((List<String>) grant.get("allowed_actions")).contains("system:admin/system_index"))
                .flatMap(grant -> ((List<String>) grant.get("index_patterns")).stream())
                .collect(Collectors.toSet());
            Set<String> registered = descriptors.stream().map(SystemIndexDescriptor::getIndexPattern).collect(Collectors.toSet());
            assertEquals(registered, granted);
        }
    }

    @SuppressWarnings("unchecked")
    public void testOnlyTheDefaultForecastResultIndicesGrantDeleteAndBulk() throws Exception {
        List<Map<String, Object>> indexPermissions = (List<Map<String, Object>>) permissions().get("index_permissions");
        // Deleting a forecaster deletes its results from the default result indices, which cannot be system indices.
        List<String> defaults = actionsFor(indexPermissions, "opensearch-forecast-results*");
        assertTrue("default forecast results grant delete: " + defaults, defaults.contains("indices:data/write/delete*"));
        assertTrue("default forecast results grant bulk: " + defaults, defaults.contains("indices:data/write/bulk*"));
        // The custom result indices that users name get no delete grant.
        for (String custom : List.of("opensearch-ad-plugin-result*", "opensearch-forecast-result*")) {
            List<String> actions = actionsFor(indexPermissions, custom);
            assertFalse(
                custom + " grants no delete: " + actions,
                actions.stream().anyMatch(a -> a.startsWith("indices:data/write/delete"))
            );
            assertFalse(custom + " grants no bulk: " + actions, actions.stream().anyMatch(a -> a.startsWith("indices:data/write/bulk")));
        }
    }
}
