package com.supplydrop;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/** Finds spots that are about equally far from the players. Pure maths, no Minecraft. */
public final class DropSpot {
   private static final int SAMPLES = 4000;

   public record Point(double x, double z) {
      double distance(Point o) {
         return Math.hypot(x - o.x, z - o.z);
      }
   }

   /** reached = players within the maximum distance; score = how unequal the distances are (lower is fairer). */
   private record Scored(Point point, int reached, double score) {
   }

   private DropSpot() {
   }

   /**
    * Random fair spots, fairest choices first. Every spot reaches as many players as possible within max blocks.
    * If no two players can share a drop, the spot halfway between the two closest ones is used, even though it is further than max.
    */
   public static List<Point> candidates(List<Point> players, double min, double max, int count, Random random) {
      if (players.isEmpty()) return List.of();
      List<Scored> scored = new ArrayList<>();
      for (int i = 0; i < SAMPLES; i++) {
         Point base = players.get(random.nextInt(players.size()));
         double r = max * Math.sqrt(random.nextDouble());
         double a = random.nextDouble() * Math.PI * 2;
         scored.add(score(new Point(base.x + Math.cos(a) * r, base.z + Math.sin(a) * r), players, min, max));
      }
      // The overlap can be too small to hit by chance, so also try the exact middles.
      Point closest = null;
      double closestDistance = Double.MAX_VALUE;
      for (int i = 0; i < players.size(); i++) {
         for (int j = i + 1; j < players.size(); j++) {
            Point a = players.get(i);
            Point b = players.get(j);
            Point middle = new Point((a.x + b.x) / 2, (a.z + b.z) / 2);
            scored.add(score(middle, players, min, max));
            if (a.distance(b) < closestDistance) {
               closestDistance = a.distance(b);
               closest = middle;
            }
         }
      }
      int reach = scored.stream().mapToInt(Scored::reached).max().orElse(0);
      List<Point> out = new ArrayList<>();
      if (reach < 2 && closest != null) {
         out.add(closest);
         while (out.size() < count) {
            double r = 25.0 * out.size();
            double a = random.nextDouble() * Math.PI * 2;
            out.add(new Point(closest.x + Math.cos(a) * r, closest.z + Math.sin(a) * r));
         }
         return out;
      }
      scored.removeIf(s -> s.reached < reach);
      scored.sort(Comparator.comparingDouble(Scored::score));
      double best = scored.getFirst().score;
      for (int i = 0; i < count; i++) {
         double tolerance = best + 40 + i * 25; // widen the search when earlier spots were in water
         int options = 0;
         while (options < scored.size() && scored.get(options).score <= tolerance) options++;
         out.add(refine(scored.get(random.nextInt(options)), players, min, max, random).point);
      }
      return out;
   }

   private static Scored refine(Scored spot, List<Point> players, double min, double max, Random random) {
      double step = 40;
      for (int i = 0; i < 400; i++) {
         Point p = new Point(spot.point.x + (random.nextDouble() * 2 - 1) * step, spot.point.z + (random.nextDouble() * 2 - 1) * step);
         Scored next = score(p, players, min, max);
         if (next.reached >= spot.reached && next.score < spot.score) spot = next;
         step = Math.max(2, step * 0.985);
      }
      return spot;
   }

   private static Scored score(Point p, List<Point> players, double min, double max) {
      int reached = 0;
      double near = Double.MAX_VALUE;
      double far = 0;
      for (Point player : players) {
         double d = p.distance(player);
         if (d > max) continue;
         reached++;
         near = Math.min(near, d);
         far = Math.max(far, d);
      }
      return new Scored(p, reached, reached == 0 ? Double.MAX_VALUE : far - near + 3 * Math.max(0, min - near));
   }

   static String compass(double dx, double dz) {
      String[] names = {"east", "south-east", "south", "south-west", "west", "north-west", "north", "north-east"};
      return names[Math.floorMod(Math.round(Math.atan2(dz, dx) / (Math.PI / 4)), 8)];
   }

   static String clock(int ticks) {
      int s = (Math.max(0, ticks) + 19) / 20;
      return s / 60 + ":" + (s % 60 < 10 ? "0" : "") + s % 60;
   }
}
