package dev.nostos.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.nostos.Workspace

@Composable
fun Harbor(modifier: Modifier = Modifier) { Beacon(modifier.aspectRatio(1f)) }

@Composable
fun Welcome(w: Workspace) = EndpointEditor(w)
