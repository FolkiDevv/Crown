# Auto Selector Specification

## Purpose

Defines the auto-selector behavior: periodically or manually testing candidate profiles within a scope and automatically switching the active connection to the best available node.

## Requirements

### Requirement: Automatic node selection
The app SHALL, when auto-selector mode is enabled for the running connection, test candidate profiles and switch the active node to the best-scoring available candidate without user intervention.

#### Scenario: Current node degrades
- **WHEN** the active node fails its test while another candidate passes
- **THEN** the app switches the connection to a passing candidate and shows the switch in the UI

### Requirement: Ranking before a start does not wait on another test
When a start must rank the selector's members but another test session holds the test engine for more than 5 s, the
start SHALL go ahead on the pool as it stands and the ranking SHALL continue once the engine is free. That ranking
SHALL NOT test again a member whose result the other session stored meanwhile, and SHALL rebuild the running
selector only when the best members change.

#### Scenario: Connect during a manual group test
- **GIVEN** a URL test of a whole group is running
- **WHEN** the user connects an auto-selector whose plan wants measurements
- **THEN** the core starts within about 5 s plus its own start time, the group test is not stopped, and after it
  ends only the members it left untested are tested

### Requirement: Every candidate failing
When every member of the running selector fails while the device has a network, the service SHALL NOT restart the
connection unless a rebuild can run other members than the running ones. It SHALL instead ask the running core to
re-check its members and show that no server answers. It MUST NOT URL-test again a member whose failure was recorded
since the previous rebuild of the same outage, and only a member that answered SHALL end the rebuild backoff.

#### Scenario: All servers down, nothing else to try
- **GIVEN** a running auto-selector whose whole pool is in the running build
- **WHEN** every member stops answering while the network works
- **THEN** the connection is not restarted, the core re-checks the members, and the status says that no server answers
- **AND** once a member answers again the core switches to it without a restart

### Requirement: No rebuild without internet
While the last network check of the simple interface found no internet in the current physical network less than
10 minutes ago, and such checks still run for the current traffic mode, the service SHALL NOT rebuild or restart an
auto-selector whose members all fail, the same as with no network at all. Otherwise (an older finding, classic
interface, another traffic mode) the rules above apply unchanged.

#### Scenario: Network check found no internet
- **GIVEN** «Авто» in the simple interface and a network check of the current network that found no internet
- **WHEN** every member of the running selector fails
- **THEN** the connection is not rebuilt or restarted

### Requirement: Start in another network
For the managed «Авто», a stored test result taken before the running VPN session first saw the current physical
network (any result, when that network is new or unknown) SHALL NOT be passed to the core as warm health, SHALL NOT
order the build, and the core SHALL NOT restore the last run's pick from its cache file when such results were
dropped. Other selectors keep every valid result.

#### Scenario: Connect on cellular after a Wi-Fi session
- **GIVEN** results from a Wi-Fi session that ranked server A first
- **WHEN** the user connects «Авто» on cellular with Wi-Fi off
- **THEN** the core starts without warm health, the members follow the group order, and the first pick is the first
  member of the build, not A and not the cache file's pick

### Requirement: Android's word on the network
The managed «Авто», «Авто · белые списки» and country selectors SHALL run on the core's own `crown-auto-selector`.
The `:bg` process SHALL tell the core the physical default network (never the VPN) on each change, and that the device
woke after 5 min or more of deep sleep. A check made while the network is lost SHALL NOT count against a server.

#### Scenario: Airplane mode on and off
- **GIVEN** «Авто» connected, its servers working
- **WHEN** airplane mode goes on, then off
- **THEN** the core logs the network lost, then back or changed, and no server is taken as failed afterwards

### Requirement: Learning from experience
The managed «Авто», «Авто · белые списки» and country selectors SHALL remember, for each physical network, the server
that worked last and the servers that froze real traffic, and use it when they start or the network changes. The
`:bg` process SHALL give the core a name of the network that is the same whenever the device is back in it (gateways and
prefixes; one name for every mobile network), and SHALL keep the core's memory in a file outside every backup, written
at most every 15 s while connected and when the core closes. The memory SHALL hold no names of networks or servers in
the clear and SHALL NOT be sent anywhere; telemetry sends only the state of the switch. The switch in the settings
SHALL be on by default and act from the next connection on; while off, nothing is learned and the file is left as it is.

#### Scenario: Connect again after the process was killed
- **GIVEN** «Авто» that left a server which froze real traffic in this network and stayed on another one
- **WHEN** the `:bg` process is killed and the user connects again in the same network
- **THEN** «Авто» starts from the server it stayed on, not from the one that froze

#### Scenario: The first start of a process
- **GIVEN** a `:bg` process that has just started (a boot, the tile, a restart after a kill)
- **WHEN** it starts a core with one of these selectors
- **THEN** the core has heard of the physical network, or that there is none, before the selector starts

#### Scenario: Back in a known network
- **GIVEN** «Авто» that stayed on server A on Wi-Fi and on server B on mobile data
- **WHEN** the device returns to that Wi-Fi and A answers its check
- **THEN** «Авто» moves to A, and the server card says that A worked in this network last time

#### Scenario: Learning switched off
- **GIVEN** a running «Авто» that learns
- **WHEN** the user turns the switch off
- **THEN** the connection keeps running, the app offers to reconnect, and from the next connection on the memory file
  does not change

### Requirement: Failover time
When the active node stops answering (connections refused, or accepted with no reply) while another candidate is
confirmed working, the selector SHALL move new connections to that candidate within 20 s of the first failed
connection. The app's managed selectors SHALL use check settings chosen for that (passive judging by real connections,
a short watch interval and check timeout), and the app MAY ask the running core to re-check every member when its own
check through the selector fails.

#### Scenario: Server stops answering with a confirmed standby
- **GIVEN** a running auto-selector with two members, both confirmed working
- **WHEN** the active member starts accepting connections without ever replying
- **THEN** within 20 s new connections go through the other member

#### Scenario: Check timeout of the managed selectors
- **GIVEN** the managed «Авто» and an auto-selector the user made
- **WHEN** the configuration of each is built
- **THEN** the managed one gives up a check of a server after 3.5 s, and the user's one keeps the core's default of 5 s

### Requirement: Candidate scope
The user SHALL be able to constrain auto-selector to a group and to a minimum number of candidates, and the selector SHALL only switch among profiles within that scope.

#### Scenario: Restricted scope
- **WHEN** auto-selector is scoped to one group
- **THEN** nodes outside that group are never selected

### Requirement: Manual pinning
The user SHALL be able to pin a specific node, suspending automatic switching; the pin SHALL be releasable by the user and by a control action, after which automatic selection resumes.

#### Scenario: Pin and release
- **WHEN** the user pins a node and later releases the pin
- **THEN** automatic selection resumes on the next evaluation

### Requirement: Selector state visibility
The auto-selector SHALL expose its current choice and last test results to the UI and connection notification, so the user can see which node is active and why.

While the running core learns and no server is pinned, the simple interface's server card SHALL say why the selector is
on its server for 15 min after a switch.

#### Scenario: Selector status screen
- **WHEN** the user opens the auto-selector status screen
- **THEN** current node, candidates, and latest test latencies are shown
