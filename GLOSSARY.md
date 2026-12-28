# AppsOnAir Push

The AppsOnAir Push Android SDK: delivers push notifications to a device and, with in-app messaging, shows messages inside the app while it is open.

## Language

### In-app messaging

**In-app message**:
A message authored in the console that the app shows on screen while it is open, without a push or notification permission.
_Avoid_: Campaign, IAM (in prose), popup

**Display**:
One showing of an in-app message on screen, from the moment it becomes visible until it is dismissed. A message that fails to load or times out was never displayed.
_Avoid_: Show, view, impression (an impression is the event reported for a display)

**Audience**:
Who an in-app message is for: Everyone, Segments, Specific people, or Test devices.
_Avoid_: Target, recipients

**Specific people**:
An audience of users picked by name in the console; it reaches every device each picked user is logged in on. Individual devices cannot be picked.
_Avoid_: Specific devices, specific subscriptions

**Segment**:
A saved, named set of rules in the console that decides which users belong to it.
_Avoid_: Filter, group, list

**Test device**:
A device flagged in the console's Test devices list, used to try in-app messages before they reach real users.
_Avoid_: Test user, QA device

### Identity

**User**:
A person the host app identifies by external ID through login; one user can have several devices.
_Avoid_: Person, people (outside the console label "Specific people"), customer

### Usage

**Session**:
One continuous period of app use. A new one starts when the app is launched, or when it returns after more than 30 seconds in the background.
_Avoid_: Visit, app open (as a noun), foreground
