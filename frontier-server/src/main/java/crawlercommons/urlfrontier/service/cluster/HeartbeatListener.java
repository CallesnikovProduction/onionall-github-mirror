// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.cluster;

import java.util.List;

/** Representation of the Frontier instances so that the heartbeats can communicate with them * */
public interface HeartbeatListener {
    /** Used by heartbeat to identify a Frontier * */
    String getAddress();

    /**
     * Reports observed cluster membership. Implementations retaining the list must take their own
     * snapshot and safely publish it to request-processing threads.
     */
    void setNodes(List<String> n);
}
