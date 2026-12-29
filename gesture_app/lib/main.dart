import 'package:flutter/material.dart';

import 'screens/home_screen.dart';
import 'stats_store.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  await StatsStore.instance.load();
  runApp(const GestureApp());
}

class GestureApp extends StatelessWidget {
  const GestureApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Gesture Classifier',
      theme: ThemeData(
        colorScheme: ColorScheme.fromSeed(seedColor: Colors.teal),
      ),
      home: const HomeScreen(),
    );
  }
}
