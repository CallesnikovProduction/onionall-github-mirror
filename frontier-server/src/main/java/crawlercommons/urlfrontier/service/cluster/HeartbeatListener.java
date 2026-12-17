// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.cluster;

import java.util.List;

/**
 * <b>Representation of the Frontier instances so that the heartbeats can communicate with them *.</b>
 *
 * <p>Принимает изменения состава узлов; не выполняет сетевую проверку.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public interface HeartbeatListener {
    /**
     * <b>Used by heartbeat to identify a Frontier *.</b>
     *
     * @return used by heartbeat to identify a Frontier *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    String getAddress();

    /**
     * <b>Report back to the assigner with the list of nodes in the cluster *.</b>
     *
     * @param n количество элементов
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    void setNodes(List<String> n);
}
