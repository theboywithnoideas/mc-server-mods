package com.supplydrop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.supplydrop.DropSpot.Point;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class DropSpotTest {
   private static List<Point> spots(long seed, Point... players) {
      List<Point> out = DropSpot.candidates(List.of(players), 200, 1000, 16, new Random(seed));
      assertEquals(16, out.size());
      return out;
   }

   private static void fair(double allowedSpread, Point... players) {
      for (long seed = 0; seed < 100; seed++) {
         Point p = spots(seed, players).getFirst();
         double near = Double.MAX_VALUE, far = 0;
         for (Point q : players) {
            near = Math.min(near, p.distance(q));
            far = Math.max(far, p.distance(q));
         }
         assertTrue(far <= 1000, "too far: " + far);
         assertTrue(near >= 190, "too close: " + near);
         assertTrue(far - near <= allowedSpread, "unfair: " + near + " to " + far);
      }
   }

   @Test
   void twoAndThreePlayersAreEquallyFar() {
      fair(20, new Point(0, 0), new Point(700, 300));
      fair(20, new Point(5000, -4000), new Point(5010, -4000));
      fair(20, new Point(0, 0), new Point(800, 0), new Point(300, 700));
   }

   @Test
   void spotsAreRandom() {
      Point a = spots(1, new Point(0, 0), new Point(100, 0)).getFirst();
      Point b = spots(2, new Point(0, 0), new Point(100, 0)).getFirst();
      assertTrue(a.distance(b) > 20);
   }

   @Test
   void barelyInReachUsesTheMiddle() {
      Point p = spots(3, new Point(0, 0), new Point(1999, 0)).getFirst();
      assertTrue(p.distance(new Point(999.5, 0)) < 40);
   }

   @Test
   void farApartPlayersGetTheHalfwayPoint() {
      Point p = spots(4, new Point(0, 0), new Point(6000, 0), new Point(50000, 0)).getFirst();
      assertEquals(3000, p.x(), 0.01);
      assertEquals(0, p.z(), 0.01);
   }

   @Test
   void biggestGroupWinsOverAStraggler() {
      for (Point p : spots(5, new Point(0, 0), new Point(300, 0), new Point(0, 300), new Point(20000, 0)))
         for (Point q : List.of(new Point(0, 0), new Point(300, 0), new Point(0, 300))) assertTrue(p.distance(q) <= 1000);
   }

   @Test
   void onePlayerWorksForTheCommand() {
      double d = spots(6, new Point(0, 0)).getFirst().distance(new Point(0, 0));
      assertTrue(d >= 190 && d <= 1000);
   }

   @Test
   void directionsAndClock() {
      assertEquals("north", DropSpot.compass(0, -10));
      assertEquals("south-east", DropSpot.compass(10, 10));
      assertEquals("west", DropSpot.compass(-10, 0));
      assertEquals("9:05", DropSpot.clock(545 * 20));
   }
}
