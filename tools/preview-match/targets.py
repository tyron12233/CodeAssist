#!/usr/bin/env python3
"""Preview Match targets: the screens a round asks players to recreate.

One entry per target. `shared` is what both the reference and the scaffold start with: the colours, and small
helper composables, so that a round is about arranging things rather than typing them. `solution` is the body of
the reference; `starter` is the body the player begins from. Run this to write each target's two files under
`app/ide-desktop/src/test/resources/preview-match-targets/` (which PreviewMatchTargetsTest renders through the
real preview) and the SQL that publishes them.

A target has to be finishable inside its `seconds`, and no round is longer than five minutes: keep `solution` to
about ten short lines, and put anything longer into a helper.
"""
import json, os, sys

IMPORTS = """import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
"""

INK = "val Ink = Color(0xFF1B1B1F)\nval Muted = Color(0xFF6B6B73)\n"

TARGETS = []

def target(id, title, tier, seconds, shared, solution, starter):
    assert seconds <= 300, f"{id}: a round is five minutes at most"
    TARGETS.append(dict(id=id, title=title, tier=tier, seconds=seconds, shared=shared, solution=solution, starter=starter))

# ---- tier 1: one idea, a handful of lines -------------------------------------------------------------------------

target("chip-row", "Topic chips", 1, 150, INK + """val Violet = Color(0xFF6750A4)
val Teal = Color(0xFF00897B)
val Green = Color(0xFF2E7D32)
val Slate = Color(0xFF455A64)
val Rose = Color(0xFFD81B60)

@Composable
fun Chip(label: String, color: Color) {
    Box(Modifier.clip(RoundedCornerShape(16.dp)).background(color).padding(horizontal = 14.dp, vertical = 8.dp)) {
        Text(label, fontSize = 14.sp, color = Color.White)
    }
}
""", """    Column(Modifier.padding(20.dp)) {
        Text("Topics", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Chip("Kotlin", Violet)
            Chip("Compose", Teal)
            Chip("Android", Green)
        }
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Chip("Gradle", Slate)
            Chip("Design", Rose)
        }
    }
""", """    Column(Modifier.padding(20.dp)) {
        Text("Topics", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Chip("Kotlin", Violet)
        // Compose in Teal, Android in Green, then Gradle in Slate and Design in Rose
    }
""")

target("confirm-dialog", "Confirm dialog", 1, 150, INK + """val Soft = Color(0xFFE7E7EC)
val Danger = Color(0xFFC62828)

@Composable
fun Pill(label: String, background: Color, text: Color) {
    Box(Modifier.clip(RoundedCornerShape(22.dp)).background(background).padding(horizontal = 22.dp, vertical = 11.dp)) {
        Text(label, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = text)
    }
}
""", """    Column(Modifier.padding(24.dp)) {
        Text("Delete project?", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text("This cannot be undone.", Modifier.padding(top = 6.dp), fontSize = 14.sp, color = Muted)
        Row(Modifier.padding(top = 24.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Pill("Cancel", Soft, Ink)
            Pill("Delete", Danger, Color.White)
        }
    }
""", """    Column(Modifier.padding(24.dp)) {
        Text("Delete project?", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text("This cannot be undone.", fontSize = 14.sp, color = Muted)
        Pill("Cancel", Soft, Ink)
        // and a "Delete" pill in Danger with white text, beside it
    }
""")

target("skill-bars", "Skill bars", 1, 180, INK + """val Violet = Color(0xFF6750A4)
val Teal = Color(0xFF00897B)
val Amber = Color(0xFFFFA000)

@Composable
fun Bar(label: String, length: Int, color: Color) {
    Column(Modifier.padding(top = 14.dp)) {
        Text(label, fontSize = 13.sp, color = Muted)
        Box(Modifier.padding(top = 4.dp).width(length.dp).height(12.dp).clip(RoundedCornerShape(6.dp)).background(color))
    }
}
""", """    Column(Modifier.padding(24.dp)) {
        Text("Skills", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Bar("Kotlin", 240, Violet)
        Bar("Compose", 180, Teal)
        Bar("Testing", 110, Amber)
    }
""", """    Column(Modifier.padding(24.dp)) {
        Text("Skills", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Bar("Kotlin", 100, Violet)
        // Kotlin is 240 long. Compose is 180 in Teal, Testing is 110 in Amber.
    }
""")

target("sign-in", "Sign-in panel", 1, 180, INK + """val Field = Color(0xFFF0F1F5)
val Brand = Color(0xFF6750A4)

@Composable
fun Input(label: String) {
    Box(
        Modifier.padding(top = 12.dp).fillMaxWidth().height(52.dp).clip(RoundedCornerShape(12.dp)).background(Field).padding(start = 16.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(label, fontSize = 15.sp, color = Muted)
    }
}

@Composable
fun PrimaryButton(label: String) {
    Box(
        Modifier.padding(top = 20.dp).fillMaxWidth().height(52.dp).clip(RoundedCornerShape(26.dp)).background(Brand),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White)
    }
}
""", """    Column(Modifier.padding(24.dp)) {
        Text("Welcome back", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text("Sign in to keep building", Modifier.padding(bottom = 12.dp), fontSize = 14.sp, color = Muted)
        Input("Email")
        Input("Password")
        PrimaryButton("Sign in")
    }
""", """    Column(Modifier.padding(24.dp)) {
        Text("Welcome back", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text("Sign in to keep building", fontSize = 14.sp, color = Muted)
        Input("Email")
        // a "Password" input, then a "Sign in" button
    }
""")

# ---- tier 2: two ideas to combine ---------------------------------------------------------------------------------

target("profile-card", "Profile card", 2, 210, INK + """val Accent = Color(0xFF3F51B5)
val Panel = Color(0xFFE8EAF6)

@Composable
fun Avatar() {
    Box(Modifier.size(56.dp).clip(CircleShape).background(Accent))
}

@Composable
fun FollowButton() {
    Box(
        Modifier.padding(top = 20.dp).fillMaxWidth().height(48.dp).clip(RoundedCornerShape(24.dp)).background(Accent),
        contentAlignment = Alignment.Center,
    ) {
        Text("Follow", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White)
    }
}
""", """    Column(Modifier.padding(24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Avatar()
            Column(Modifier.padding(start = 16.dp)) {
                Text("Ada Lovelace", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink)
                Text("Mathematician", fontSize = 14.sp, color = Muted)
            }
        }
        Box(Modifier.padding(top = 20.dp).fillMaxWidth().height(96.dp).clip(RoundedCornerShape(16.dp)).background(Panel))
        FollowButton()
    }
""", """    Column(Modifier.padding(24.dp)) {
        Avatar()
        Text("Ada Lovelace", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text("Mathematician", fontSize = 14.sp, color = Muted)
        FollowButton()
        // The avatar sits beside the two lines. Between them and the button is a Panel box, 96 high, corners 16.
    }
""")

target("stat-tiles", "Stat tiles", 2, 210, INK + """val Teal = Color(0xFF00897B)
val Amber = Color(0xFFFFA000)
val Rose = Color(0xFFD81B60)

@Composable
fun Tile(value: String, label: String, color: Color, modifier: Modifier) {
    Column(modifier.height(96.dp).clip(RoundedCornerShape(16.dp)).background(color).padding(12.dp)) {
        Text(value, fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Color.White)
        Text(label, fontSize = 13.sp, color = Color.White)
    }
}
""", """    Column(Modifier.padding(20.dp)) {
        Text("This week", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Row(Modifier.padding(top = 16.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Tile("42", "Builds", Teal, Modifier.weight(1f))
            Tile("7", "Streak", Amber, Modifier.weight(1f))
            Tile("3", "Wins", Rose, Modifier.weight(1f))
        }
    }
""", """    Column(Modifier.padding(20.dp)) {
        Text("This week", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Tile("42", "Builds", Teal, Modifier.width(88.dp))
        // Three tiles share one row equally: 42 Builds (Teal), 7 Streak (Amber), 3 Wins (Rose)
    }
""")

target("message-thread", "Message thread", 2, 240, INK + """val Soft = Color(0xFFE9E9EF)
val Brand = Color(0xFF3F51B5)

@Composable
fun Bubble(text: String, background: Color, ink: Color) {
    Box(Modifier.clip(RoundedCornerShape(18.dp)).background(background).padding(horizontal = 14.dp, vertical = 9.dp)) {
        Text(text, fontSize = 15.sp, color = ink)
    }
}
""", """    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) { Bubble("Ready for the match?", Soft, Ink) }
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) { Bubble("Always.", Brand, Color.White) }
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) { Bubble("First to 95% wins", Soft, Ink) }
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) { Bubble("Go!", Brand, Color.White) }
    }
""", """    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Bubble("Ready for the match?", Soft, Ink)
        Bubble("Always.", Brand, Color.White)
        // Their bubbles (Soft) sit at the left, yours (Brand) at the right.
        // Then "First to 95% wins" from them and "Go!" from you.
    }
""")

target("traffic-light", "Traffic light", 2, 210, INK + """val Case = Color(0xFF263238)
val Red = Color(0xFFE53935)
val Amber = Color(0xFFFFB300)
val Green = Color(0xFF43A047)

@Composable
fun Lamp(color: Color) {
    Box(Modifier.size(56.dp).clip(CircleShape).background(color))
}
""", """    Column(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(
            Modifier.clip(RoundedCornerShape(28.dp)).background(Case).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Lamp(Red)
            Lamp(Amber)
            Lamp(Green)
        }
        Text("Wait", Modifier.padding(top = 12.dp), fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Ink)
    }
""", """    Column(Modifier.fillMaxWidth().padding(top = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Lamp(Red)
        Text("Wait", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Ink)
        // Three lamps (Red, Amber, Green), 12 apart, stacked inside a Case box with corners 28 and 16 of padding.
        // The box starts 24 from the top, and "Wait" sits 12 under it.
    }
""")

target("price-card", "Price card", 2, 240, INK + """val Panel = Color(0xFFF1EEF9)
val Brand = Color(0xFF6750A4)

@Composable
fun Feature(text: String) {
    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(Brand))
        Text(text, Modifier.padding(start = 10.dp), fontSize = 14.sp, color = Ink)
    }
}

@Composable
fun UpgradeButton() {
    Box(
        Modifier.padding(top = 18.dp).fillMaxWidth().height(46.dp).clip(RoundedCornerShape(23.dp)).background(Brand),
        contentAlignment = Alignment.Center,
    ) {
        Text("Upgrade", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color.White)
    }
}
""", """    Column(Modifier.padding(20.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Panel).padding(20.dp)) {
        Text("Pro", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Brand)
        Text("$9", fontSize = 40.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text("per month", fontSize = 13.sp, color = Muted)
        Feature("Unlimited builds")
        Feature("Private projects")
        UpgradeButton()
    }
""", """    Column(Modifier.padding(20.dp)) {
        Text("Pro", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Brand)
        Text("$9", fontSize = 40.sp, fontWeight = FontWeight.Bold, color = Ink)
        Feature("Unlimited builds")
        // "per month" under the price, a second feature "Private projects", then the upgrade button.
        // All of it sits on a Panel card with corners 20 and 20 of padding inside.
    }
""")

# ---- tier 3: a small screen ---------------------------------------------------------------------------------------

target("dashboard-grid", "Dashboard grid", 3, 270, INK + """val Violet = Color(0xFF6750A4)
val Teal = Color(0xFF00897B)
val Amber = Color(0xFFFFA000)
val Rose = Color(0xFFD81B60)

@Composable
fun Square(label: String, color: Color, modifier: Modifier) {
    Box(modifier.height(120.dp).clip(RoundedCornerShape(18.dp)).background(color).padding(14.dp), contentAlignment = Alignment.BottomStart) {
        Text(label, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White)
    }
}
""", """    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Square("Files", Violet, Modifier.weight(1f))
            Square("Builds", Teal, Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Square("Tests", Amber, Modifier.weight(1f))
            Square("Deploys", Rose, Modifier.weight(1f))
        }
    }
""", """    Column(Modifier.padding(16.dp)) {
        Square("Files", Violet, Modifier.width(140.dp))
        // A two by two grid, 12 apart: Files (Violet), Builds (Teal), then Tests (Amber), Deploys (Rose)
    }
""")

target("music-player", "Music player", 3, 300, INK + """val Violet = Color(0xFF6750A4)
val Soft = Color(0xFFE2DDF0)

@Composable
fun Dot(size: Int, color: Color) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(color))
}
""", """    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(120.dp).clip(RoundedCornerShape(20.dp)).background(Violet))
        Text("Night Drive", Modifier.padding(top = 14.dp), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text("Synth Avenue", fontSize = 13.sp, color = Muted)
        Box(Modifier.padding(top = 14.dp).fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Soft)) {
            Box(Modifier.width(120.dp).height(6.dp).background(Violet))
        }
        Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Dot(40, Soft)
            Dot(56, Violet)
            Dot(40, Soft)
        }
    }
""", """    Column(Modifier.padding(24.dp)) {
        Box(Modifier.size(120.dp).clip(RoundedCornerShape(20.dp)).background(Violet))
        Text("Night Drive", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text("Synth Avenue", fontSize = 13.sp, color = Muted)
        Dot(56, Violet)
        // Everything is centred. Under the titles: a Soft track 6 high with 120 of it filled Violet,
        // then three dots in a row: 40 Soft, 56 Violet, 40 Soft.
    }
""")

target("calendar-strip", "Calendar strip", 3, 270, INK + """val Brand = Color(0xFF00897B)
val Soft = Color(0xFFEFF3F2)

@Composable
fun Day(name: String, number: String, selected: Boolean) {
    Column(
        Modifier.width(48.dp).clip(RoundedCornerShape(16.dp)).background(if (selected) Brand else Soft).padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(name, fontSize = 12.sp, color = if (selected) Color.White else Muted)
        Text(number, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = if (selected) Color.White else Ink)
    }
}
""", """    Column(Modifier.padding(20.dp)) {
        Text("December", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Row(Modifier.padding(top = 16.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Day("Mon", "14", false)
            Day("Tue", "15", false)
            Day("Wed", "16", true)
            Day("Thu", "17", false)
            Day("Fri", "18", false)
        }
    }
""", """    Column(Modifier.padding(20.dp)) {
        Text("December", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Day("Mon", "14", false)
        // Five days spread across one row: Mon 14, Tue 15, Wed 16 (selected), Thu 17, Fri 18
    }
""")

# ---- more of each tier ---------------------------------------------------------------------------------------------

target("notice-banner", "Notice banner", 1, 150, INK + """val Panel = Color(0xFFE3F2FD)
val Blue = Color(0xFF1565C0)

@Composable
fun Badge() {
    Box(Modifier.size(40.dp).clip(CircleShape).background(Blue))
}
""", """    Row(
        Modifier.padding(20.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Panel).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Badge()
        Column(Modifier.padding(start = 14.dp)) {
            Text("Build finished", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Ink)
            Text("Installed in 12 seconds", fontSize = 13.sp, color = Muted)
        }
    }
""", """    Column(Modifier.padding(20.dp)) {
        Badge()
        Text("Build finished", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text("Installed in 12 seconds", fontSize = 13.sp, color = Muted)
        // The badge sits beside the two lines, all inside a Panel card with corners 18 and 16 of padding
    }
""")

target("rating-dots", "Rating", 1, 150, INK + """val Gold = Color(0xFFFFB300)
val Empty = Color(0xFFE4E4EA)

@Composable
fun Dot(color: Color) {
    Box(Modifier.size(34.dp).clip(CircleShape).background(color))
}
""", """    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("How was the round?", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink)
        Row(Modifier.padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Dot(Gold)
            Dot(Gold)
            Dot(Gold)
            Dot(Gold)
            Dot(Empty)
        }
        Text("4 out of 5", Modifier.padding(top = 14.dp), fontSize = 14.sp, color = Muted)
    }
""", """    Column(Modifier.padding(24.dp)) {
        Text("How was the round?", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink)
        Dot(Gold)
        Text("4 out of 5", fontSize = 14.sp, color = Muted)
        // Everything centred. Five dots in a row, 10 apart: four Gold and one Empty.
    }
""")

target("settings-rows", "Settings rows", 1, 180, INK + """val On = Color(0xFF2E7D32)
val Off = Color(0xFFCFCFD6)

@Composable
fun Setting(label: String, enabled: Boolean) {
    Row(
        Modifier.padding(top = 14.dp).fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 16.sp, color = Ink)
        Box(Modifier.width(46.dp).height(26.dp).clip(RoundedCornerShape(13.dp)).background(if (enabled) On else Off))
    }
}
""", """    Column(Modifier.padding(24.dp)) {
        Text("Editor", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Setting("Auto save", true)
        Setting("Word wrap", false)
        Setting("Inlay hints", true)
        Setting("Minimap", false)
    }
""", """    Column(Modifier.padding(24.dp)) {
        Text("Editor", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Setting("Auto save", false)
        // Auto save is on. Then Word wrap (off), Inlay hints (on), Minimap (off).
    }
""")

target("step-indicator", "Step indicator", 1, 180, INK + """val Brand = Color(0xFF6750A4)
val Idle = Color(0xFFDAD5EA)

@Composable
fun Step(number: String, done: Boolean) {
    Box(Modifier.size(40.dp).clip(CircleShape).background(if (done) Brand else Idle), contentAlignment = Alignment.Center) {
        Text(number, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = if (done) Color.White else Ink)
    }
}

@Composable
fun Link(done: Boolean) {
    Box(Modifier.width(44.dp).height(4.dp).background(if (done) Brand else Idle))
}
""", """    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Step("1", true)
            Link(true)
            Step("2", true)
            Link(false)
            Step("3", false)
        }
        Text("Step 2 of 3", Modifier.padding(top = 16.dp), fontSize = 15.sp, color = Muted)
    }
""", """    Column(Modifier.padding(24.dp)) {
        Step("1", true)
        Link(true)
        Text("Step 2 of 3", fontSize = 15.sp, color = Muted)
        // Centred, in one row: step 1 (done), a done link, step 2 (done), an idle link, step 3 (not done)
    }
""")

target("weather-card", "Weather card", 2, 240, INK + """val Sky = Color(0xFF1E88E5)
val Mist = Color(0xFFE3F2FD)

@Composable
fun Hour(time: String, degrees: String) {
    Column(
        Modifier.clip(RoundedCornerShape(14.dp)).background(Mist).padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(time, fontSize = 12.sp, color = Muted)
        Text(degrees, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Ink)
    }
}
""", """    Column(Modifier.padding(24.dp)) {
        Text("Manila", fontSize = 16.sp, color = Muted)
        Text("31°", fontSize = 56.sp, fontWeight = FontWeight.Bold, color = Sky)
        Text("Sunny, light breeze", fontSize = 14.sp, color = Ink)
        Row(Modifier.padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Hour("9 am", "28°")
            Hour("12 pm", "31°")
            Hour("3 pm", "30°")
        }
    }
""", """    Column(Modifier.padding(24.dp)) {
        Text("Manila", fontSize = 16.sp, color = Muted)
        Text("31°", fontSize = 56.sp, fontWeight = FontWeight.Bold, color = Sky)
        Hour("9 am", "28°")
        // "Sunny, light breeze" under the temperature, then three hours in a row, 10 apart:
        // 9 am 28°, 12 pm 31°, 3 pm 30°
    }
""")

target("todo-list", "To-do list", 2, 210, INK + """val Done = Color(0xFF2E7D32)
val Open = Color(0xFFD9D9E0)

@Composable
fun Todo(text: String, done: Boolean) {
    Row(Modifier.padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(22.dp).clip(RoundedCornerShape(6.dp)).background(if (done) Done else Open))
        Text(text, Modifier.padding(start = 12.dp), fontSize = 16.sp, color = if (done) Muted else Ink)
    }
}
""", """    Column(Modifier.padding(20.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color(0xFFF6F6F9)).padding(20.dp)) {
        Text("Today", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Todo("Fix the build", true)
        Todo("Write the tests", true)
        Todo("Ship the release", false)
    }
""", """    Column(Modifier.padding(20.dp)) {
        Text("Today", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Todo("Fix the build", true)
        // "Write the tests" (done) and "Ship the release" (not done).
        // The list sits on a card: Color(0xFFF6F6F9), corners 20, 20 of padding inside.
    }
""")

target("order-summary", "Order summary", 2, 240, INK + """val Rule = Color(0xFFE2E2E8)

@Composable
fun Line(label: String, amount: String) {
    Row(Modifier.padding(top = 12.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, fontSize = 15.sp, color = Muted)
        Text(amount, fontSize = 15.sp, color = Ink)
    }
}
""", """    Column(Modifier.padding(24.dp)) {
        Text("Your order", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Line("Keyboard", "$48")
        Line("Shipping", "$6")
        Box(Modifier.padding(top = 14.dp).fillMaxWidth().height(1.dp).background(Rule))
        Row(Modifier.padding(top = 14.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Total", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
            Text("$54", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
        }
    }
""", """    Column(Modifier.padding(24.dp)) {
        Text("Your order", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Line("Keyboard", "$48")
        Text("Total", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text("$54", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
        // A "Shipping" line of $6, then a Rule 1 high, then Total and $54 at either end of one row
    }
""")

target("color-palette", "Colour palette", 2, 210, INK + """val Coral = Color(0xFFFF7043)
val Sun = Color(0xFFFFCA28)
val Leaf = Color(0xFF66BB6A)
val Sea = Color(0xFF26A69A)
val Sky = Color(0xFF42A5F5)
val Plum = Color(0xFFAB47BC)

@Composable
fun Swatch(color: Color) {
    Box(Modifier.size(80.dp).clip(RoundedCornerShape(16.dp)).background(color))
}
""", """    Column(Modifier.padding(24.dp)) {
        Text("Palette", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Swatch(Coral)
            Swatch(Sun)
            Swatch(Leaf)
        }
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Swatch(Sea)
            Swatch(Sky)
            Swatch(Plum)
        }
    }
""", """    Column(Modifier.padding(24.dp)) {
        Text("Palette", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Swatch(Coral)
        // Two rows of three, 12 apart: Coral, Sun, Leaf, then Sea, Sky, Plum
    }
""")

target("product-card", "Product card", 2, 240, INK + """val Photo = Color(0xFFFFE0B2)
val Brand = Color(0xFFEF6C00)

@Composable
fun AddButton() {
    Box(Modifier.clip(RoundedCornerShape(18.dp)).background(Brand).padding(horizontal = 18.dp, vertical = 9.dp)) {
        Text("Add", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color.White)
    }
}
""", """    Column(Modifier.padding(20.dp)) {
        Box(Modifier.fillMaxWidth().height(130.dp).clip(RoundedCornerShape(20.dp)).background(Photo))
        Text("Desk lamp", Modifier.padding(top = 14.dp), fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text("Warm light, three levels", fontSize = 13.sp, color = Muted)
        Row(
            Modifier.padding(top = 14.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("$24", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
            AddButton()
        }
    }
""", """    Column(Modifier.padding(20.dp)) {
        Text("Desk lamp", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text("Warm light, three levels", fontSize = 13.sp, color = Muted)
        Text("$24", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        AddButton()
        // A Photo box on top, full width, 130 high, corners 20. The price and the button share the last row,
        // one at each end.
    }
""")

target("bar-chart", "Bar chart", 3, 270, INK + """val Bar = Color(0xFF5C6BC0)
val Peak = Color(0xFFEF5350)

@Composable
fun Pillar(day: String, height: Int, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.width(34.dp).height(height.dp).clip(RoundedCornerShape(8.dp)).background(color))
        Text(day, Modifier.padding(top = 6.dp), fontSize = 12.sp, color = Muted)
    }
}
""", """    Column(Modifier.padding(24.dp)) {
        Text("Builds this week", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink)
        Row(
            Modifier.padding(top = 20.dp).fillMaxWidth().height(190.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom,
        ) {
            Pillar("Mon", 60, Bar)
            Pillar("Tue", 110, Bar)
            Pillar("Wed", 160, Peak)
            Pillar("Thu", 90, Bar)
            Pillar("Fri", 130, Bar)
        }
    }
""", """    Column(Modifier.padding(24.dp)) {
        Text("Builds this week", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink)
        Pillar("Mon", 60, Bar)
        // Five columns spread across a row 190 high, standing on its bottom edge:
        // Mon 60, Tue 110, Wed 160 (Peak), Thu 90, Fri 130
    }
""")

target("leaderboard", "Leaderboard", 3, 270, INK + """val Gold = Color(0xFFFFB300)
val Plain = Color(0xFFE6E6EC)
val Lift = Color(0xFFFFF8E1)

@Composable
fun Place(rank: String, name: String, score: String, first: Boolean) {
    Row(
        Modifier.padding(top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(if (first) Lift else Color.White).padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(34.dp).clip(CircleShape).background(if (first) Gold else Plain), contentAlignment = Alignment.Center) {
            Text(rank, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Ink)
        }
        Text(name, Modifier.padding(start = 12.dp).weight(1f), fontSize = 16.sp, color = Ink)
        Text(score, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Ink)
    }
}
""", """    Column(Modifier.padding(20.dp)) {
        Text("Today's top", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Place("1", "Ada", "279", true)
        Place("2", "Alan", "264", false)
        Place("3", "Grace", "251", false)
        Text("You are 12th", Modifier.padding(top = 14.dp), fontSize = 13.sp, color = Muted)
    }
""", """    Column(Modifier.padding(20.dp)) {
        Text("Today's top", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Place("1", "Ada", "279", false)
        // Ada is first (true). Then 2 Alan 264 and 3 Grace 251, and "You are 12th" in Muted, 13 big, 14 below.
    }
""")

target("keypad", "Keypad", 3, 300, INK + """val Key = Color(0xFFECECF1)
val Call = Color(0xFF2E7D32)

@Composable
fun Digit(label: String) {
    Box(Modifier.size(56.dp).clip(CircleShape).background(Key), contentAlignment = Alignment.Center) {
        Text(label, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Ink)
    }
}
""", """    Column(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("415 2", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Ink)
        Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Digit("1")
            Digit("2")
            Digit("3")
        }
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Digit("4")
            Digit("5")
            Digit("6")
        }
        Box(Modifier.padding(top = 14.dp).size(56.dp).clip(CircleShape).background(Call))
    }
""", """    Column(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("415 2", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Ink)
        Digit("1")
        // Two rows of three digits, 16 apart: 1 2 3, then 4 5 6. The first row is 14 under the number, the
        // second 12 under the first. Under them, 14 down, a Call circle 56 across.
    }
""")

target("onboarding", "Onboarding", 3, 270, INK + """val Brand = Color(0xFF00897B)
val Faint = Color(0xFFCFE8E5)

@Composable
fun Pager(current: Boolean) {
    Box(Modifier.width(if (current) 22.dp else 8.dp).height(8.dp).clip(RoundedCornerShape(4.dp)).background(if (current) Brand else Faint))
}

@Composable
fun NextButton() {
    Box(
        Modifier.padding(top = 20.dp).fillMaxWidth().height(48.dp).clip(RoundedCornerShape(24.dp)).background(Brand),
        contentAlignment = Alignment.Center,
    ) {
        Text("Next", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White)
    }
}
""", """    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(96.dp).clip(CircleShape).background(Faint))
        Text("Build anywhere", Modifier.padding(top = 16.dp), fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text("A real IDE in your pocket", fontSize = 14.sp, color = Muted)
        Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Pager(true)
            Pager(false)
            Pager(false)
        }
        NextButton()
    }
""", """    Column(Modifier.padding(24.dp)) {
        Text("Build anywhere", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text("A real IDE in your pocket", fontSize = 14.sp, color = Muted)
        Pager(true)
        NextButton()
        // Centred, with a Faint circle 96 across on top. Three pagers in a row, 6 apart: the first is current.
    }
""")

def reference(t):
    return IMPORTS + "\n" + t["shared"] + "\n@Preview\n@Composable\nfun Target() {\n" + t["solution"] + "}\n"

def scaffold(t):
    return (IMPORTS + "\n// Recreate the target. Its colours and building blocks are below; the layout is yours.\n" +
            t["shared"] + "\n@Preview\n@Composable\nfun Attempt() {\n" + t["starter"] + "}\n")

def main():
    root = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    out = os.path.join(root, "app/ide-desktop/src/test/resources/preview-match-targets")
    os.makedirs(out, exist_ok=True)
    index = []
    for t in TARGETS:
        open(os.path.join(out, t["id"] + ".reference.kt.txt"), "w").write(reference(t))
        open(os.path.join(out, t["id"] + ".scaffold.kt.txt"), "w").write(scaffold(t))
        index.append({k: t[k] for k in ("id", "title", "tier", "seconds")} | {"solutionLines": len(t["solution"].strip().splitlines())})
    json.dump(index, open(os.path.join(out, "index.json"), "w"), indent=2)
    sql = ["-- Preview Match targets, generated by tools/preview-match/targets.py. Re-runnable.",
           "update public.preview_targets set approved = false where id not in (" + ", ".join("'%s'" % t["id"] for t in TARGETS) + ");"]
    for t in TARGETS:
        ref, scaf = reference(t), scaffold(t)
        assert "$t$" not in ref + scaf
        sql.append(f"""insert into public.preview_targets (id, title, tier, reference, scaffold, width_dp, height_dp, seconds, approved)
values ('{t["id"]}', '{t["title"]}', {t["tier"]}, $t${ref}$t$, $t${scaf}$t$, 320, 320, {t["seconds"]}, true)
on conflict (id) do update set title = excluded.title, tier = excluded.tier, reference = excluded.reference,
  scaffold = excluded.scaffold, width_dp = excluded.width_dp, height_dp = excluded.height_dp, seconds = excluded.seconds, approved = excluded.approved;""")
    dest = sys.argv[1] if len(sys.argv) > 1 else os.path.join(out, "targets.sql")
    open(dest, "w").write("\n".join(sql) + "\n")
    for i in index: print(f'{i["id"]:16} tier {i["tier"]}  {i["seconds"]:3d}s  {i["solutionLines"]:2d} lines to the solution')

if __name__ == "__main__":
    main()
